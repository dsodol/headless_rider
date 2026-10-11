package com.sodol.ucai.qwen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.japp.core.cfg.DS_Cfg;
import com.sodol.japp.core.cfg.DS_Label;
import com.sodol.japp.core.cfg.DS_ORM;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Application-wide Qwen endpoints. The API key is never part of UCAI settings or sessions:
 * it is read from {@code .qwen_api_key} in japp's cloud storage directory when a request is sent.
 */
public final class QwenSettings implements DS_Cfg {
    public static final String DEFAULT_BASE_URL = "https://token-plan.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1";
    public static final String DEFAULT_ANTHROPIC_BASE_URL = "https://token-plan.ap-southeast-1.maas.aliyuncs.com/apps/anthropic";
    public static final String KEY_FILE = ".qwen_api_key";

    @DS_ORM @DS_Label("Qwen OpenAI-compatible base URL")
    public volatile String baseUrl = DEFAULT_BASE_URL;
    @DS_ORM @DS_Label("Qwen Anthropic-compatible base URL (reserved)")
    public volatile String anthropicBaseUrl = DEFAULT_ANTHROPIC_BASE_URL;
    /** Supplied by the host: japp's cloud storage path on the desktop, the same default headless. */
    public volatile Path cloudStorageDirectory = defaultCloudStorageDirectory();

    /** Mirrors japp's BaseApp default, which the headless HTTP server cannot ask for. */
    public static Path defaultCloudStorageDirectory() {
        return Path.of(System.getProperty("user.home"), "OneDrive", ".japp");
    }

    /** Reads the saved UcaiSubapp options without SWT, as AgentHomes does for the HTTP server. */
    public static QwenSettings load(Path applicationDirectory) throws IOException {
        QwenSettings settings = new QwenSettings();
        Path file = applicationDirectory.resolve("data_runtime/com_sodol_ucai_apps_Ucai__cfg/"
                + "com_sodol_japp_subapps_ucai_UcaiSubapp__cfg.json");
        if (!Files.exists(file)) return settings;
        JsonNode saved = new ObjectMapper().readTree(Files.readString(file));
        if (saved == null || !saved.isObject()) throw new IOException("Invalid UCAI application settings.");
        JsonNode values = saved.path("qwen");
        if (values.hasNonNull("baseUrl") && !values.path("baseUrl").asText().isBlank()) settings.baseUrl = values.path("baseUrl").asText();
        if (values.hasNonNull("anthropicBaseUrl")) settings.anthropicBaseUrl = values.path("anthropicBaseUrl").asText();
        return settings;
    }

    public Path keyFile() { return cloudStorageDirectory.resolve(KEY_FILE); }

    /** Called only before an API request; the value is never logged or stored by UCAI. */
    public String apiKey() throws IOException {
        Path file = keyFile();
        if (!Files.isRegularFile(file)) throw new IllegalStateException("Qwen API key file not found: " + file);
        String key = Files.readString(file, StandardCharsets.UTF_8).strip();
        if (key.isEmpty() || key.contains("\n") || key.contains("\r"))
            throw new IllegalStateException("Qwen API key file must contain exactly one key: " + file);
        return key;
    }

    public String effectiveBaseUrl(String sessionOverride) {
        String value = sessionOverride == null || sessionOverride.isBlank() ? baseUrl : sessionOverride;
        if (value == null || value.isBlank()) value = DEFAULT_BASE_URL;
        value = value.strip();
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        if (!value.startsWith("https://")) throw new IllegalArgumentException("Qwen base URL must use https://");
        return value;
    }
}
