package com.sodol.ucai.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/** Opens PostgreSQL connections without creating or migrating a schema. */
public final class UcaiDatabase {
    private final DatabaseSettings settings;

    public UcaiDatabase(DatabaseSettings settings) {
        this.settings = settings;
    }

    public Connection openConnection() throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", settings.user());
        properties.setProperty("password", settings.password());
        properties.setProperty("connectTimeout", "5");
        return DriverManager.getConnection(settings.url(), properties);
    }

    public void checkConnection() throws SQLException {
        try (Connection connection = openConnection()) {
            if (!connection.isValid(5)) {
                throw new SQLException("PostgreSQL connection check failed.");
            }
        }
    }
}
