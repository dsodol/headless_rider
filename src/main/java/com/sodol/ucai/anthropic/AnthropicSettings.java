package com.sodol.ucai.anthropic;

import com.fasterxml.jackson.databind.JsonNode;
import com.sodol.japp.core.cfg.DS_Cfg;
import com.sodol.japp.core.cfg.DS_Label;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.ucai.session.UcaiSavedOptions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Application-wide Anthropic Messages API endpoint. The API key is never part of UCAI settings or
 * sessions: it is read from {@code .anthropic_api_key} in japp's cloud storage directory when a
 * request is sent, as the Qwen agent reads its own key file.
 */
public final class AnthropicSettings implements DS_Cfg {
    public static final String DEFAULT_BASE_URL = "https://api.anthropic.com";
    public static final String KEY_FILE = ".anthropic_api_key";
    /** The anthropic-version header; the Messages API keeps this value across model generations. */
    public static final String API_VERSION = "2023-06-01";

    @DS_ORM @DS_Label("Anthropic API base URL")
    public volatile String baseUrl = DEFAULT_BASE_URL;
    /** Supplied by the host: japp's cloud storage path on the desktop, the same default headless. */
    public volatile Path cloudStorageDirectory = defaultCloudStorageDirectory();

    /** Mirrors japp's BaseApp default, which the headless HTTP server cannot ask for. */
    public static Path defaultCloudStorageDirectory() {
        return Path.of(System.getProperty("user.home"), "OneDrive", ".japp");
    }

    /** Reads the saved UcaiSubapp options without SWT, as AgentHomes does for the HTTP server. */
    public static AnthropicSettings load(Path applicationDirectory) throws IOException {
        AnthropicSettings settings = new AnthropicSettings();
        JsonNode saved = UcaiSavedOptions.read(applicationDirectory);
        if (saved == null) return settings;
        JsonNode values = saved.path("anthropic");
        if (values.hasNonNull("baseUrl") && !values.path("baseUrl").asText().isBlank()) settings.baseUrl = values.path("baseUrl").asText();
        return settings;
    }

    public Path keyFile() { return cloudStorageDirectory.resolve(KEY_FILE); }

    /** Called only before an API request; the value is never logged or stored by UCAI. */
    public String apiKey() throws IOException {
        Path file = keyFile();
        if (!Files.isRegularFile(file)) throw new IllegalStateException("Anthropic API key file not found: " + file);
        String key = Files.readString(file, StandardCharsets.UTF_8).strip();
        if (key.isEmpty() || key.contains("\n") || key.contains("\r"))
            throw new IllegalStateException("Anthropic API key file must contain exactly one key: " + file);
        return key;
    }

    public String effectiveBaseUrl(String sessionOverride) {
        String value = sessionOverride == null || sessionOverride.isBlank() ? baseUrl : sessionOverride;
        if (value == null || value.isBlank()) value = DEFAULT_BASE_URL;
        value = value.strip();
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        if (!value.startsWith("https://")) throw new IllegalArgumentException("Anthropic base URL must use https://");
        return value;
    }
}
