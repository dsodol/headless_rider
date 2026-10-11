package com.sodol.ucai.codex_terminal;

import com.fasterxml.jackson.databind.JsonNode;
import com.sodol.japp.subapps.codex_ui.CodexTranscriptReader;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Copies an interactive Codex session's rollout into UCAI.
 *
 * <p>Codex writes the conversation to its own JSONL rollout; HR's reader turns new bytes into
 * display entries and reports the offset to resume from. Everything it produces is stored here, so
 * UCAI owns the transcript even after the rollout is rotated, pruned, or the Codex home changes.
 * Parsing stays HR's: this class only discovers the file, persists, and advances the cursor.</p>
 *
 * <p>Runs on its own daemon thread; it never touches SWT and never writes to the rollout.</p>
 */
public final class CodexTerminalFollower {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final long POLL_MS = 400;
    /** Codex writes its first rollout line within seconds; generous for a slow disk or first run. */
    private static final long DISCOVERY_TIMEOUT_MS = 120_000;

    private final CodexTerminalStore store;
    private final UUID sessionId;
    private final Path codexHome;
    private final Path workingDirectory;
    private final Consumer<String> onFailure;
    private volatile Thread worker;
    private volatile boolean stopped;
    private volatile Path rollout;
    private volatile long offset;

    public CodexTerminalFollower(CodexTerminalStore store, UUID sessionId, Path codexHome,
                                 Path workingDirectory, Consumer<String> onFailure) {
        this.store = store;
        this.sessionId = sessionId;
        this.codexHome = codexHome;
        this.workingDirectory = workingDirectory;
        this.onFailure = onFailure;
    }

    /** Snapshot the rollout directory with this immediately before launching Codex. */
    public static Set<Path> snapshot(Path codexHome) { return CodexTranscriptReader.snapshotRecent(codexHome); }

    /**
     * @param before        rollouts that existed before launch, used to spot the new one
     * @param knownSession  the session id already adopted, or null when this is a first launch
     * @param fromOffset    bytes of the rollout already stored
     */
    public synchronized void start(final Set<Path> before, final String knownSession, long fromOffset) {
        if (worker != null) return;
        offset = fromOffset;
        stopped = false;
        Thread thread = new Thread(new Runnable() {
            @Override public void run() { follow(before, knownSession); }
        }, "ucai-codex-rollout-" + sessionId);
        thread.setDaemon(true);
        worker = thread;
        thread.start();
    }

    public synchronized void stop() {
        stopped = true;
        Thread thread = worker;
        worker = null;
        if (thread != null) thread.interrupt();
    }

    /** A final pass so entries written just before shutdown are not lost. */
    public void drain() {
        try { consume(); }
        catch (Exception error) { log.debug("Codex terminal session {}: final drain failed", sessionId, error); }
    }

    private void follow(Set<Path> before, String knownSession) {
        long deadline = System.nanoTime() + DISCOVERY_TIMEOUT_MS * 1_000_000L;
        boolean reported = false;
        while (!stopped) {
            try {
                if (rollout == null) {
                    if (!discover(before, knownSession) && System.nanoTime() > deadline && !reported) {
                        reported = true;
                        // Not fatal: the terminal still works, only UCAI's copy is missing.
                        fail("Codex has not written a conversation file yet, so nothing is being saved.");
                    }
                } else {
                    consume();
                }
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception error) {
                log.warn("Codex terminal session {}: following the rollout failed", sessionId, error);
                fail("Could not save the Codex conversation: " + message(error));
                return;
            }
            try { Thread.sleep(POLL_MS); }
            catch (InterruptedException stop) { Thread.currentThread().interrupt(); return; }
        }
    }

    /** Adopts the rollout: the one already recorded, else the single new file under this cwd. */
    private boolean discover(Set<Path> before, String knownSession) throws Exception {
        if (knownSession != null && !knownSession.isBlank()) {
            Path located = CodexTranscriptReader.locate(codexHome, knownSession);
            if (located == null) return false;
            rollout = located;
            return true;
        }
        CodexTranscriptReader.Discovered found = CodexTranscriptReader.findNew(codexHome, before, workingDirectory);
        if (found == null) return false;
        // Recorded before any entry is stored, so a restart resumes the same conversation.
        store.adoptRollout(sessionId, found.sessionId(), found.file().toString());
        rollout = found.file();
        log.info("Codex terminal session {}: following {} ({})", sessionId, found.file(), found.sessionId());
        return true;
    }

    private void consume() throws Exception {
        Path file = rollout;
        if (file == null || !Files.isReadable(file)) return;
        // showAll keeps every line: the transcript decides later what to display.
        CcTranscriptReader.Tail tail = CodexTranscriptReader.parseFrom(file, offset, true);
        if (tail.entries().isEmpty()) {
            offset = tail.nextOffset();
            return;
        }
        List<JsonNode> payloads = new ArrayList<>();
        for (CcTranscriptReader.Entry entry : tail.entries()) payloads.add(CodexTerminalTranscript.payload(entry));
        // Entries and the cursor move together, so a failure never skips past unstored entries.
        store.append(sessionId, payloads, tail.nextOffset());
        offset = tail.nextOffset();
    }

    private void fail(String message) {
        if (onFailure != null) onFailure.accept(message);
    }

    private static String message(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
    }
}
