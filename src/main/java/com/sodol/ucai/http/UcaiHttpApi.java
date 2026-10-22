package com.sodol.ucai.http;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.db.DatabaseSettings;
import com.sodol.ucai.db.UcaiDatabase;
import com.sodol.ucai.project.ProjectStore;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Base64;
import java.util.UUID;

/** Standalone, SWT-free HTTP entry point using UCAI's saved PostgreSQL settings. */
public final class UcaiHttpApi {
    /** Shared by this CLI and the server UcaiSubapp hosts, so one token opens either. */
    public static Path defaultTokenFile(Path workingDirectory) {
        return workingDirectory.resolve("data_runtime/http-api-token");
    }

    /** The bearer token in the file, generated on first use. */
    public static String token(Path tokenFile) throws java.io.IOException {
        Files.createDirectories(tokenFile.getParent());
        if (!Files.exists(tokenFile)) {
            byte[] bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
            try {
                Files.writeString(tokenFile, Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) + "\n",
                        StandardOpenOption.CREATE_NEW);
            } catch (FileAlreadyExistsException ignored) { /* Another local startup generated it. */ }
        }
        return Files.readString(tokenFile).trim();
    }

    /** What a client needs to find a running server: its address, this process and the token file. */
    public static String discovery(String url, Path tokenFile, String schema) throws java.io.IOException {
        ObjectNode discovery = ApiJson.object().put("url", url).put("pid", ProcessHandle.current().pid())
                .put("tokenFile", tokenFile.toString()).put("schema", schema);
        return ApiJson.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(discovery);
    }

    public static void main(String[] args) throws Exception {
        Path workingDirectory = Path.of(".").toAbsolutePath().normalize();
        Path tokenFile = null;
        Path discoveryFile = null;
        int port = 8787;
        boolean check = false;
        Path cloudDirectory = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--wd" -> workingDirectory = Path.of(args[++i]).toAbsolutePath().normalize();
                case "--cloud-dir" -> cloudDirectory = Path.of(args[++i]).toAbsolutePath().normalize();
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--token-file" -> tokenFile = Path.of(args[++i]).toAbsolutePath().normalize();
                case "--discovery-file" -> discoveryFile = Path.of(args[++i]).toAbsolutePath().normalize();
                case "--check-schema" -> check = true;
                case "--help" -> {
                    System.out.println("UcaiHttpApi [--wd directory] [--port 8787|0] [--token-file path]"
                            + " [--discovery-file path] [--cloud-dir directory] [--check-schema]");
                    System.out.println("--cloud-dir is japp's cloud storage directory containing .qwen_api_key and .anthropic_api_key"
                            + " (default: %USERPROFILE%\\OneDrive\\.japp).");
                    System.out.println("--check-schema creates and removes only a generated ucai_pm_check_<uuid> schema.");
                    return;
                }
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }
        if (!Files.isDirectory(workingDirectory)) throw new IllegalArgumentException("Working directory does not exist.");
        if (port < 0 || port > 65535) throw new IllegalArgumentException("Port is outside 0..65535.");
        if (tokenFile == null) tokenFile = defaultTokenFile(workingDirectory);
        String token = token(tokenFile);
        UcaiDatabase database = new UcaiDatabase(DatabaseSettings.load(workingDirectory));
        String schema = check ? "ucai_pm_check_" + UUID.randomUUID().toString().replace("-", "") : ProjectStore.SCHEMA;
        ProjectStore projects = new ProjectStore(database, schema);
        Path published = null;
        boolean safeToClean = true;
        try {
            projects.initialize();
            com.sodol.ucai.qwen.QwenSettings qwen = com.sodol.ucai.qwen.QwenSettings.load(workingDirectory);
            com.sodol.ucai.anthropic.AnthropicSettings anthropic = com.sodol.ucai.anthropic.AnthropicSettings.load(workingDirectory);
            if (cloudDirectory != null) { qwen.cloudStorageDirectory = cloudDirectory; anthropic.cloudStorageDirectory = cloudDirectory; }
            final UcaiHttpServer server = new UcaiHttpServer(projects, workingDirectory, port, token, null, null, qwen, anthropic, false);
            safeToClean = false;
            try {
                Thread hook = new Thread(new Runnable() {
                    @Override public void run() {
                        try { server.close(); }
                        catch (Exception error) { System.err.println("HTTP shutdown could not save all sessions."); }
                    }
                }, "ucai-http-shutdown");
                Runtime.getRuntime().addShutdownHook(hook);
                try {
                    server.start();
                    if (discoveryFile == null) discoveryFile = workingDirectory.resolve(
                            "data_runtime/http-api-" + java.net.URI.create(server.url()).getPort() + ".json");
                    Files.createDirectories(discoveryFile.getParent());
                    Files.writeString(discoveryFile, discovery(server.url(), tokenFile, schema), StandardOpenOption.CREATE_NEW);
                    published = discoveryFile;
                    System.out.println("UCAI HTTP ready: " + server.url());
                    System.out.println("Discovery: " + discoveryFile);
                    if (check) System.out.println("Isolated check schema: " + schema);
                    server.awaitStop();
                } finally {
                    try { Runtime.getRuntime().removeShutdownHook(hook); }
                    catch (IllegalStateException ignored) { /* JVM shutdown is already in progress. */ }
                }
            } finally {
                server.close();
                safeToClean = true;
            }
        } finally {
            if (safeToClean && published != null) Files.deleteIfExists(published);
            if (safeToClean && check) {
                if (!schema.matches("ucai_pm_check_[0-9a-f]{32}")) throw new IllegalStateException("Invalid check schema.");
                try (Connection connection = database.openConnection(); Statement statement = connection.createStatement()) {
                    statement.setQueryTimeout(20);
                    statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
                }
                System.out.println("Removed isolated check schema: " + schema);
            }
        }
    }
}
