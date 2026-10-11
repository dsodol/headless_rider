package com.sodol.ucai.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The UcaiSubapp options HeadlessRider saved, read without SWT for the HTTP API and CLI tools.
 * japp keeps them in data_runtime/<app class>__cfg/<subapp class>__cfg.json, dots and $ as
 * underscores (BaseApp_Generic_Foundation, PojoReflectorCore.getStorageKey). Names are spelled
 * out instead of taken from the class literals so this stays free of the SWT app classes.
 */
public final class UcaiSavedOptions {
    /** UcaiSubapp's own default, so the Options checkbox and the HTTP API agree before anything is saved. */
    public static final boolean DEFAULT_CLAUDE_CHANNEL_SERVER = true;

    private UcaiSavedOptions() {}

    public static Path file(Path workingDirectory) {
        return workingDirectory.resolve("data_runtime/com_sodol_headless_rider_apps_HeadlessRider__cfg/"
                + "com_sodol_japp_subapps_ucai_UcaiSubapp__cfg.json");
    }

    /** The saved options object, or null when the subapp has not saved any yet. */
    public static JsonNode read(Path workingDirectory) throws IOException {
        Path file = file(workingDirectory);
        if (!Files.exists(file)) return null;
        JsonNode saved = new ObjectMapper().readTree(Files.readString(file));
        if (saved == null || !saved.isObject()) throw new IOException("Invalid UCAI application settings: " + file);
        return saved;
    }

    /** UCAI Options "Use Claude channel server": whether Claude sessions may launch hr-channel. */
    public static boolean claudeChannelServer(Path workingDirectory) throws IOException {
        JsonNode saved = read(workingDirectory);
        return saved == null ? DEFAULT_CLAUDE_CHANNEL_SERVER
                : saved.path("claudeChannelServer").asBoolean(DEFAULT_CLAUDE_CHANNEL_SERVER);
    }
}
