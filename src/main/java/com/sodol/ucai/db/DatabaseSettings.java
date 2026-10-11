package com.sodol.ucai.db;

import com.fasterxml.jackson.databind.JsonNode;
import com.sodol.ucai.session.UcaiSavedOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.file.Path;

public record DatabaseSettings(String url, String user, String password) {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    /** The connection used until one is saved; the desktop subapp's Options start from these values. */
    public static final DatabaseSettings DEFAULTS =
            new DatabaseSettings("jdbc:postgresql://localhost:5432/ucai", "postgres", "");

    /** Reads the saved UcaiSubapp options without SWT; nothing saved yet means the defaults. */
    public static DatabaseSettings load(Path workingDirectory) throws IOException {
        Path file = UcaiSavedOptions.file(workingDirectory);
        JsonNode config = UcaiSavedOptions.read(workingDirectory);
        if (config == null) {
            log.info("No saved UCAI settings at {}; using the default PostgreSQL connection {}", file, DEFAULTS.url());
            return DEFAULTS;
        }
        String url = config.path("databaseUrl").asText(DEFAULTS.url());
        if (url.isBlank()) throw new IOException("Saved PostgreSQL settings have a blank database URL: " + file);
        return new DatabaseSettings(url,
                config.path("databaseUser").asText(DEFAULTS.user()),
                config.path("databasePassword").asText(DEFAULTS.password()));
    }
}
