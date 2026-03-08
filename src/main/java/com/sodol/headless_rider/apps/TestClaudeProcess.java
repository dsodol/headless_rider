package com.sodol.headless_rider.apps;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Single test: spawn claude.exe --print with stdin from NUL.
 * 15s hard timeout. Logs to test_claude_process.log.
 */
public class TestClaudeProcess {

    private static PrintWriter out;

    public static void main(String[] args) throws Exception {
        Path logFile = Path.of("test_claude_process.log");
        out = new PrintWriter(Files.newBufferedWriter(logFile, StandardCharsets.UTF_8), true);

        String claude = "C:\\Users\\dsodo\\.local\\bin\\claude.exe";

        log("Spawning: " + claude + " --print \"Say hi\"");

        //ProcessBuilder pb = new ProcessBuilder(claude, "--print", "Say hi");
        ProcessBuilder pb = new ProcessBuilder("claude", "--print", "--system-prompt=\"\"", "--output-format=\"json\"", "hello");
        pb.redirectErrorStream(true);
        pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("NUL")));

        Process process = pb.start();
        log("PID: " + process.pid());

        // Hard timeout: kill after 15s
        Thread killer = new Thread(() -> {
            try {
                Thread.sleep(15_000);
                if (process.isAlive()) {
                    log("=== TIMEOUT 15s — killing ===");
                    process.descendants().forEach(ph -> {
                        log("  child: PID=" + ph.pid() + " cmd=" + ph.info().command().orElse("?"));
                    });
                    process.destroyForcibly();
                }
            } catch (InterruptedException ignored) {}
        });
        killer.setDaemon(true);
        //killer.start();

        // Try reading
        log("Calling getInputStream().read()...");
        int b = process.getInputStream().read();
        log("read() returned: " + b + (b >= 0 ? " (char: '" + (char) b + "')" : " (EOF)"));

        if (b >= 0) {
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            String line;
            int n = 0;
            while ((line = br.readLine()) != null) {
                n++;
                log("[LINE " + n + "] " + line);
                if (n > 50) { log("Stopping after 50 lines"); break; }
            }
            log("EOF after " + n + " lines");
        }

        int exit = process.waitFor();
        log("Exit code: " + exit);

        killer.interrupt();
        log("Done");
        out.close();
    }

    private static synchronized void log(String msg) {
        String ts = java.time.LocalTime.now().toString();
        String formatted = "[" + ts + "] " + msg;
        System.out.println(formatted);
        if (out != null) {
            out.println(formatted);
            out.flush();
        }
    }
}
