// Copy of com.sodol.elog_engine.CheckReport from the elog_ide project: what the check route returns.
package com.sodol.headless_rider.elog;

import java.nio.file.Path;
import java.util.List;

/**
 * Result of verifying a project or one document. Categories are {@code syntax}, {@code keyword}
 * and {@code name}; severities {@code error} and {@code warning}. {@code single} marks a
 * one-document check, {@code file} is then its path.
 */
public record CheckReport(String engine, String title, int files, boolean syslibIncluded, boolean single, Path file,
                          long millis, List<Finding> findings) {
    public record Finding(Path file, int line, int column, String category, String severity, String message) {}

    public int errors() { return countSeverity("error"); }

    public int warnings() { return countSeverity("warning"); }

    public int count(String category) {
        int count = 0;
        for (Finding finding : findings) if (finding.category().equals(category)) count++;
        return count;
    }

    private int countSeverity(String severity) {
        int count = 0;
        for (Finding finding : findings) if (finding.severity().equals(severity)) count++;
        return count;
    }
}
