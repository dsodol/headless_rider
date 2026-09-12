// Copy of com.sodol.elog_engine.ElogBackup from the elog_ide project.
package com.sodol.headless_rider.elog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Timestamped copies of an Elog document under the working directory, written by every host
 * that edits Elog (the SWT editor, ElogIdeWeb) the same way TinyMceBackup does for TMC.
 */
public final class ElogBackup {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy_MM_dd_HH_mm_ss_SSS");

    private static final String BACKUP_SUBDIR = "data_runtime/japp_elog_backups";

    private ElogBackup() {}

    /** Writes the encoded file bytes as name.timestamp.ext under the working directory; null when the write failed. */
    public static Path write(Path workingDir, Path originalFile, byte[] bytes) {
        try {
            Path backupDir = workingDir.resolve(BACKUP_SUBDIR);
            Files.createDirectories(backupDir);

            String fileName = originalFile.getFileName().toString();
            int dot = fileName.lastIndexOf('.');
            String base = dot >= 0 ? fileName.substring(0, dot) : fileName;
            String ext = dot >= 0 ? fileName.substring(dot) : "";

            String stamp = LocalDateTime.now().format(TS);
            Path target = backupDir.resolve(base + "." + stamp + ext);

            Files.write(target, bytes);
            log.trace("Backup written: {}", target);
            return target;
        } catch (IOException e) {
            log.error("Backup failed for {}", originalFile, e);
            return null;
        }
    }
}
