package com.sodol.ucai.cli_util_apps.test;

import com.sodol.ucai.db.DatabaseSettings;
import com.sodol.ucai.db.UcaiDatabase;

import java.nio.file.Path;

/** Checks the saved PostgreSQL connection without changing the database. */
public final class TestPostgresConnection {
    public static void main(String[] args) throws Exception {
        if (args.length > 1) {
            throw new IllegalArgumentException("Usage: TestPostgresConnection [working-directory]");
        }
        Path workingDirectory = Path.of(args.length == 0 ? "." : args[0]).toAbsolutePath().normalize();
        new UcaiDatabase(DatabaseSettings.load(workingDirectory)).checkConnection();
        System.out.println("PostgreSQL connection OK.");
    }
}
