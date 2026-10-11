package com.sodol.ucai.session;

import com.sodol.ucai.project.Project;
import java.nio.file.Files;
import java.nio.file.Path;

/** A session never obtains its workspace from the UCAI process directory. */
public final class SessionDirectory {
    private SessionDirectory() { }

    public static Path require(String value) {
        String normalized = Project.normalizeDirectory(value);
        if (normalized == null) throw new IllegalArgumentException("Choose an absolute working directory.");
        Path directory = Path.of(normalized);
        if (!Files.isDirectory(directory))
            throw new IllegalArgumentException("Working directory does not exist: " + directory);
        return directory;
    }
}
