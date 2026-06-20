package com.sodol.dscw.cli_util_apps;

import ch.qos.logback.classic.Level;
import com.sodol.infra.AppLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Path;

/**
 * Minimal CLI utility — a convention probe.
 *
 * <p>Confirms the standard CLI shape used across this project before building the
 * terminal-conformance util. It:</p>
 * <ul>
 *   <li>requires {@code --wd <dir>} and fails fast if absent (DS guide 5.3);</li>
 *   <li>initialises {@link AppLogger} so logs land in the STANDARD location
 *       {@code <wd>/logs/<fully.qualified.ClassName>/<ClassName>_running_<PID>.log};</li>
 *   <li>logs its PID and a "Startup complete" marker (DS guide 5.4 / 7.1);</li>
 *   <li>does one trivial, observable unit of work.</li>
 * </ul>
 *
 * <p>Args:</p>
 * <ul>
 *   <li>{@code --wd <dir>}   working directory for logs (required)</li>
 *   <li>{@code --name <s>}   optional greeting target (default "world")</li>
 * </ul>
 *
 * <p>Logger declaration follows the project law:
 * {@code LoggerFactory.getLogger(MethodHandles.lookup().lookupClass())}.</p>
 */
public class SimpleCliProbe {

    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    public static void main(String[] args) {
        // --wd is required (DS guide 5.3). Validate BEFORE logging exists — the
        // logger needs the working directory to choose its log folder — so the
        // failure path writes to stderr and exits fast.
        Path wd = null;
        String name = "world";
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--wd"   -> { if (i + 1 < args.length) wd = Path.of(args[++i]); }
                case "--name" -> { if (i + 1 < args.length) name = args[++i]; }
                default       -> { /* ignore unknown args */ }
            }
        }
        if (wd == null) {
            System.err.println("ERROR: --wd <working-dir> is required.");
            System.exit(2);
        }

        // Logs to: <wd>/logs/com.sodol.dscw.cli_util_apps.SimpleCliProbe/
        //          SimpleCliProbe_running_<PID>.log   (plus console at INFO).
        AppLogger.initializeWithConsole(wd, SimpleCliProbe.class, Level.INFO);

        log.info("PID: {}", ProcessHandle.current().pid());
        log.info("Args: {}", String.join(" ", args));
        log.info("Working directory: {}", wd.toAbsolutePath());
        log.info("Startup complete");

        // Trivial, observable work so a run produces a visible result.
        log.info("Hello, {}!", name);

        log.info("Done.");
    }
}
