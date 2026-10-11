package com.sodol.ucai.db;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public record DatabaseSettings(String url, String user, String password) {
    public static DatabaseSettings load(Path workingDirectory) throws IOException {
        Path file = workingDirectory.resolve("data_runtime/com_sodol_ucai_apps_Ucai__cfg/"
                + "com_sodol_japp_subapps_ucai_UcaiSubapp__cfg.json");
        JsonNode config = new ObjectMapper().readTree(Files.readString(file));
        if (config == null || !config.isObject() || config.path("databaseUrl").asText("").isBlank()) {
            throw new IOException("Saved PostgreSQL settings are missing a database URL.");
        }
        return new DatabaseSettings(config.path("databaseUrl").asText(),
                config.path("databaseUser").asText("postgres"),
                config.path("databasePassword").asText(""));
    }
}
