package com.sodol.ucai.codex_terminal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.session.SessionAgent;
import com.sodol.ucai.session.SessionConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Database-side lifecycle for an interactive Codex CLI session: history, input lease, draft and
 * settings. The conversation itself is driven by the terminal, so the operations that belong to a
 * protocol — sending, interrupting, answering approvals — are refused here rather than faked.
 */
public final class CodexTerminalAgent implements SessionAgent {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private final CodexTerminalStore store;
    private final UUID sessionId;
    private final SessionAgent.Listener listener;
    private final ExecutorService control = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override public Thread newThread(Runnable work) {
            Thread thread = new Thread(work, "ucai-codex-terminal");
            thread.setDaemon(true);
            return thread;
        }
    });
    private final Object lifecycle = new Object();
    private volatile CodexTerminalStore.Data data;
    private volatile Connection lease;
    private volatile boolean closed;

    public CodexTerminalAgent(CodexTerminalStore store, UUID sessionId, SessionAgent.Listener listener) {
        this.store = store;
        this.sessionId = sessionId;
        this.listener = listener;
    }

    public CodexTerminalStore.Data data() { return data; }
    @Override public boolean isClosed() { return closed; }
    /** The CLI owns the turn; UCAI never has a submission of its own in flight. */
    @Override public boolean isActive() { return false; }
    @Override public boolean hasPendingRequest(JsonNode id) { return false; }

    @Override public CompletableFuture<Void> open() {
        return submit(new Work() {
            @Override public void run() throws Exception {
                reserveInput();
                data = store.load(sessionId);
                listener.loaded(data, true);
                listener.status(data.nativeId() == null ? "Ready · Codex starts in the terminal" : "Resuming in the terminal", false);
            }
        });
    }

    /** Launching is the frame's job: the CLI runs in a terminal widget, not behind a pipe. */
    @Override public CompletableFuture<Void> connect() { return open(); }

    private void reserveInput() throws Exception {
        if (lease != null && !lease.isClosed() && lease.isValid(5)) return;
        if (lease != null) {
            try { lease.close(); } catch (Exception error) { log.debug("Closing expired terminal input lease", error); }
            lease = null;
        }
        lease = store.acquire(sessionId);
    }

    @Override public CompletableFuture<Void> sendAsync(String submissionId, String text, List<Path> files) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "Type into the terminal: a Codex CLI session has no programmatic submission."));
    }

    @Override public CompletableFuture<Void> interrupt() {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "Interrupt Codex in the terminal with Esc or Ctrl+C."));
    }

    @Override public CompletableFuture<Void> answer(JsonNode id, JsonNode response) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "Approvals are answered in the terminal."));
    }

    @Override public CompletableFuture<Void> models(Consumer<JsonNode> result) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                "A Codex CLI session has no model listing; models apply at launch."));
    }

    @Override public CompletableFuture<Void> setModel(final String model, final String effort) {
        return submit(new Work() {
            @Override public void run() throws Exception {
                reserveInput();
                CodexTerminalStore.Data current = store.load(sessionId);
                CodexTerminalConfig config = current.config();
                config.model = model == null ? "" : model.trim();
                config.effort = effort == null ? "" : effort.trim();
                store.saveConfig(sessionId, current.revision(), config);
                data = store.load(sessionId);
                listener.loaded(data, true);
                listener.status("Model set · applies to the next launch", false);
            }
        });
    }

    @Override public CompletableFuture<Void> saveConfig(final SessionConfig value, final long revision) {
        return submit(new Work() {
            @Override public void run() throws Exception {
                if (!(value instanceof CodexTerminalConfig config))
                    throw new IllegalArgumentException("Expected Codex terminal settings.");
                reserveInput();
                store.saveConfig(sessionId, revision, config);
                data = store.load(sessionId);
                listener.loaded(data, true);
                listener.status("Settings saved · applied on the next launch", false);
            }
        });
    }

    @Override public CompletableFuture<Void> saveDraft(JsonNode draft, final Consumer<Boolean> done) {
        final JsonNode snapshot = draft == null ? null : draft.deepCopy();
        CompletableFuture<Void> future = submit(new Work() {
            @Override public void run() throws Exception {
                reserveInput();
                if (snapshot != null) store.saveDraft(sessionId, snapshot);
            }
        });
        if (done != null) future.whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void value, Throwable error) { done.accept(error == null); }
        });
        return future;
    }

    @Override public void close(final JsonNode draft, final Consumer<Boolean> done) {
        final CompletableFuture<Boolean> result = new CompletableFuture<>();
        synchronized (lifecycle) {
            if (closed) result.complete(true);
            else control.execute(new Runnable() {
                @Override public void run() {
                    try {
                        if (draft != null && lease != null) store.saveDraft(sessionId, draft);
                        if (lease != null) { store.state(sessionId, "disconnected"); lease.close(); lease = null; }
                        synchronized (lifecycle) { closed = true; control.shutdown(); }
                        result.complete(true);
                    } catch (Exception error) {
                        log.warn("Codex terminal session {}: close failed", sessionId, error);
                        listener.failure("Could not save the session before closing: " + error.getMessage());
                        result.complete(false);
                    }
                }
            });
        }
        if (done != null) result.thenAccept(done);
    }

    private interface Work { void run() throws Exception; }

    private CompletableFuture<Void> submit(final Work work) {
        final CompletableFuture<Void> result = new CompletableFuture<>();
        synchronized (lifecycle) {
            if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Session is closed."));
            control.execute(new Runnable() {
                @Override public void run() {
                    try { work.run(); result.complete(null); }
                    catch (Exception error) {
                        try {
                            log.warn("Codex terminal session {}: {}", sessionId, error.toString());
                            listener.failure(error.getMessage() == null ? error.toString() : error.getMessage());
                        } finally { result.completeExceptionally(error); }
                    }
                }
            });
        }
        return result;
    }

    public static ObjectNode emptyDraft() {
        ObjectNode draft = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("text", "");
        draft.putArray("files");
        return draft;
    }
}
