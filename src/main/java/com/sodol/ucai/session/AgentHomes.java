package com.sodol.ucai.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.japp.core.cfg.DS_Cfg;
import com.sodol.japp.core.cfg.DS_Label;
import com.sodol.japp.core.cfg.DS_ORM;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Shared application settings for native agent profiles; independent of project workspaces. */
public final class AgentHomes implements DS_Cfg {
    @DS_ORM @DS_Label("Use custom Claude Code home")
    public volatile boolean useClaudeDataDir;
    @DS_ORM @DS_Label("Claude Code home (CLAUDE_CONFIG_DIR)")
    public volatile Path claudeDataDir;
    @DS_ORM @DS_Label("Use custom Codex home")
    public volatile boolean useCodexHome;
    // The generated options editor picks DirectoryDialog only for names ending in "Dir";
    // without that suffix the browse button offered a file chooser and no home could be picked.
    @DS_ORM @DS_Label("Codex home (CODEX_HOME)")
    public volatile Path codexHomeDir;

    public static AgentHomes load(Path applicationDirectory) throws IOException {
        AgentHomes homes = new AgentHomes();
        Path file = applicationDirectory.resolve("data_runtime/com_sodol_ucai_apps_Ucai__cfg/"
                + "com_sodol_japp_subapps_ucai_UcaiSubapp__cfg.json");
        if (!Files.exists(file)) return homes;
        JsonNode saved = new ObjectMapper().readTree(Files.readString(file));
        if (saved == null || !saved.isObject()) throw new IOException("Invalid UCAI application settings.");
        JsonNode values = saved.path("agentHomes");
        homes.useClaudeDataDir = values.path("useClaudeDataDir").asBoolean();
        homes.claudeDataDir = path(values.path("claudeDataDir").asText(""));
        homes.useCodexHome = values.path("useCodexHome").asBoolean();
        homes.codexHomeDir = path(values.path("codexHomeDir").asText(""));
        return homes;
    }

    private static Path path(String value) { return value.isBlank() ? null : Path.of(value); }

    /** null session override inherits application options; empty explicitly inherits the native environment. */
    public Path configured(AgentType type, String sessionHome) {
        if (type == AgentType.QWEN) return null;
        if (sessionHome != null) return sessionHome.isBlank() ? null : absolute(Path.of(sessionHome));
        // Both Codex agents drive the same CLI, so they share one CODEX_HOME.
        boolean enabled = switch (type) {
            case CLAUDE -> useClaudeDataDir;
            case CODEX, CODEX_TERMINAL -> useCodexHome;
            case QWEN -> false;
        };
        Path directory = switch (type) {
            case CLAUDE -> claudeDataDir;
            case CODEX, CODEX_TERMINAL -> codexHomeDir;
            case QWEN -> null;
        };
        if (!enabled) return null;
        if (directory == null || directory.toString().isBlank())
            throw new IllegalArgumentException("Choose the custom " + type.label + " home directory.");
        return absolute(directory);
    }

    private static Path absolute(Path directory) {
        if (!directory.isAbsolute()) throw new IllegalArgumentException("Agent home must be an absolute path: " + directory);
        return directory.normalize();
    }

    public String variable(AgentType type) {
        return switch (type) {
            case CLAUDE -> "CLAUDE_CONFIG_DIR";
            case CODEX, CODEX_TERMINAL -> "CODEX_HOME";
            case QWEN -> throw new IllegalArgumentException("Qwen API sessions have no native agent home.");
        };
    }

    public Path effective(AgentType type, String sessionHome) {
        if (type == AgentType.QWEN) throw new IllegalArgumentException("Not used: Qwen API sessions keep their history in UCAI.");
        Path directory = configured(type, sessionHome);
        if (directory != null) return directory;
        String inherited = System.getenv(variable(type));
        if (inherited != null && !inherited.isBlank()) return absolute(Path.of(inherited));
        return Path.of(System.getProperty("user.home"), type == AgentType.CLAUDE ? ".claude" : ".codex");
    }

    /** Called only when starting a native process, never while viewing stored history. */
    public Map<String, String> environment(AgentType type, String sessionHome) throws IOException {
        if (type == AgentType.QWEN) return Map.of();
        Path directory = configured(type, sessionHome);
        if (directory == null) return Map.of();
        Files.createDirectories(directory);
        return Map.of(variable(type), directory.toString());
    }
}
