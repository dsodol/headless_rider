package com.sodol.japp.subapps.codex_ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.sodol.japp.subapps.headless_rider.AgentTrace;
import java.io.BufferedInputStream;
import java.io.InputStream;
import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Minimal, defensive JSON-RPC 2.0 client for a {@code codex app-server} child process over
 * stdio (newline-delimited JSON). Purpose-built for the Codex "participant" observer: start the
 * process, {@code initialize}, open a thread, feed it context, and read lifecycle notifications.
 *
 * <h2>Isolation contract</h2>
 * This class must never crash the host app. Every read/write happens on daemon threads with
 * catch-all handlers; a broken pipe, malformed line, or dead process degrades to
 * {@link #isAlive()} returning false and pending requests completing exceptionally — never an
 * exception escaping to the UI thread. Callers get {@link CompletableFuture}s and are expected
 * to attach their own timeouts/handlers.
 *
 * <p>Not a general JSON-RPC client: it tracks request/response by id, forwards notifications to a
 * listener, and simply logs server-initiated requests (with read-only tools and pre-approved MCP
 * calls the observer should never receive approval prompts).</p>
 */
public class CodexAppServerClient {

    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String label;                 // for logs/threads, e.g. "codex-obs-<id>"
    private final Consumer<JsonNode> onNotification;
    private final Consumer<String> onFatal;     // called once when the connection dies; may be null

    private final Consumer<JsonNode> onServerRequest;
    private final AtomicLong idSeq = new AtomicLong(1);
    private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final AtomicBoolean alive = new AtomicBoolean(false);
    private final AtomicBoolean fatalFired = new AtomicBoolean(false);
    private final Object writeLock = new Object();
    private final Consumer<JsonNode> onTrace;
    private AgentTrace trace;

    private Process process;
    private BufferedWriter stdin;
    private Thread readerThread;
    private Thread stderrThread;

    /**
     * @param label          short id for threads/logs
     * @param onNotification receives every server notification (method-only message); off the UI thread
     * @param onFatal        called once if/when the connection dies; may be null
     */
    public CodexAppServerClient(String label, Consumer<JsonNode> onNotification, Consumer<String> onFatal) {
        this(label, onNotification, onFatal, null);
    }

    /** Server requests retain their original numeric or string id. Handlers must reply off the UI thread. */
    public CodexAppServerClient(String label, Consumer<JsonNode> onNotification, Consumer<String> onFatal,
                                Consumer<JsonNode> onServerRequest) {
        this(label, onNotification, onFatal, onServerRequest, null);
    }

    /** Complete process/stdio trace; callback enqueues observations without waiting on native replies. */
    public CodexAppServerClient(String label, Consumer<JsonNode> onNotification, Consumer<String> onFatal,
                                Consumer<JsonNode> onServerRequest, Consumer<JsonNode> onTrace) {
        this.onTrace = onTrace;
        this.trace = new AgentTrace(onTrace);
        this.onServerRequest = onServerRequest;
        this.label = label == null ? "codex-app-server" : label;
        this.onNotification = onNotification;
        this.onFatal = onFatal;
    }

    // ==================================================================== lifecycle

    /**
     * Launch the child process. Returns true on a successful spawn (not a guarantee the server
     * is ready — call {@link #initialize}). Never throws.
     *
     * @param command full command tokens, e.g. ["cmd.exe","/c","codex","app-server", ...]
     * @param cwd     working directory, or null to inherit
     * @param env     extra environment entries, or null to inherit only
     */
    public synchronized boolean start(List<String> command, Path cwd, Map<String, String> env) {
        if (alive.get()) return true;
        try {
            fatalFired.set(false);
            trace = new AgentTrace(onTrace);
            ProcessBuilder pb = new ProcessBuilder(command);
            if (cwd != null) pb.directory(cwd.toFile());
            if (env != null) pb.environment().putAll(env);
            pb.redirectErrorStream(false);
            trace.launch(pb, command, env);
            process = pb.start();
            trace.started(process);

            stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            alive.set(true);

            readerThread = new Thread(this::readLoop, label + "-reader");
            readerThread.setDaemon(true);
            readerThread.start();

            stderrThread = new Thread(this::stderrLoop, label + "-stderr");
            stderrThread.setDaemon(true);
            stderrThread.start();

            log.info("[{}] app-server started, pid={}", label, process.pid());
            return true;
        } catch (Exception e) {
            trace.failure("launch_error", e);
            log.warn("[{}] failed to start app-server: {}", label, e.toString());
            fireFatal("failed to start: " + e.getMessage());
            close();
            return false;
        }
    }

    public boolean isAlive() {
        return alive.get() && process != null && process.isAlive();
    }

    /** Best-effort shutdown: destroy the process, stop threads, fail pending requests. Never throws. */
    public synchronized void close() {
        alive.set(false);
        trace.lifecycle("close_requested");
        try {
            if (process != null) {
                List<ProcessHandle> children = process.descendants().toList();
                for (ProcessHandle child : children.reversed()) child.destroy();
                process.destroy();
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(2, TimeUnit.SECONDS);
                }
                for (ProcessHandle child : children.reversed()) if (child.isAlive()) child.destroyForcibly();
                if (readerThread != null && readerThread != Thread.currentThread()) readerThread.join(2000);
                if (stderrThread != null && stderrThread != Thread.currentThread()) stderrThread.join(2000);
                trace.exited(process);
            }
        } catch (Exception ignored) {
            // fall through to cleanup
        }
        cleanup();
        trace.lifecycle("closed");
    }

    private void cleanup() {
        try {
            if (stdin != null) stdin.close();
        } catch (Exception ignored) {
        }
        // Fail any outstanding requests so callers' futures never hang forever.
        for (Map.Entry<Long, CompletableFuture<JsonNode>> e : pending.entrySet()) {
            e.getValue().completeExceptionally(new IllegalStateException("app-server closed"));
        }
        pending.clear();
    }

    // ==================================================================== requests

    /**
     * Send a JSON-RPC request; the returned future completes with the {@code result} node (or
     * completes exceptionally on {@code error}/disconnect). Never throws synchronously.
     */
    public CompletableFuture<JsonNode> request(String method, ObjectNode params) {
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        if (!isAlive()) {
            future.completeExceptionally(new IllegalStateException("app-server not running"));
            return future;
        }
        long id = idSeq.getAndIncrement();
        pending.put(id, future);
        future.whenComplete(new java.util.function.BiConsumer<JsonNode, Throwable>() {
            @Override public void accept(JsonNode response, Throwable error) { pending.remove(id, future); }
        });

        ObjectNode msg = MAPPER.createObjectNode();
        msg.put("id", id);
        msg.put("method", method);
        msg.set("params", params != null ? params : MAPPER.createObjectNode());

        if (!writeLine(msg)) {
            pending.remove(id);
            future.completeExceptionally(new IllegalStateException("write failed"));
        }
        return future;
    }

    /** Convenience: request with a timeout applied to the returned future. */
    public CompletableFuture<JsonNode> request(String method, ObjectNode params, long timeoutMs) {
        return request(method, params).orTimeout(timeoutMs, TimeUnit.MILLISECONDS);
    }

    /** Send a JSON-RPC notification (no id, no response expected). Returns false on write failure. */
    public boolean notify(String method, ObjectNode params) {
        if (!isAlive()) return false;
        ObjectNode msg = MAPPER.createObjectNode();
        msg.put("method", method);
        msg.set("params", params != null ? params : MAPPER.createObjectNode());
        return writeLine(msg);
    }

    /** Reply to an app-server approval, user-input or elicitation request. */
    public boolean respond(JsonNode id, JsonNode result) {
        ObjectNode message = obj();
        message.set("id", id);
        message.set("result", result == null ? obj() : result);
        return isAlive() && writeLine(message);
    }

    public boolean respondError(JsonNode id, int code, String message) {
        ObjectNode response = obj();
        response.set("id", id);
        response.putObject("error").put("code", code).put("message", message);
        return isAlive() && writeLine(response);
    }

    private boolean writeLine(ObjectNode msg) {
        synchronized (writeLock) {
            long attempt = 0;
            try {
                String line = MAPPER.writeValueAsString(msg) + "\n";
                attempt = trace.writing(line);
                stdin.write(line);
                stdin.flush();
                trace.written(attempt);
                return true;
            } catch (Exception e) {
                trace.writeFailed(attempt, e);
                log.warn("[{}] write failed: {}", label, e.toString());
                alive.set(false);
                fireFatal("write failed: " + e.getMessage());
                return false;
            }
        }
    }

    // ==================================================================== read loops

    private void readLoop() {
        try (InputStream input = new BufferedInputStream(process.getInputStream())) {
            String line;
            while ((line = trace.readLine(input, Integer.MAX_VALUE, "stdout")) != null) {
                if (line.isBlank()) continue;
                dispatch(line);
            }
        } catch (Exception e) {
            trace.failure("stdout_error", e);
            if (alive.get()) log.warn("[{}] reader ended: {}", label, e.toString());
        } finally {
            trace.lifecycle("stdout_closed");
            try { process.waitFor(500, TimeUnit.MILLISECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            trace.exited(process);
            alive.set(false);
            fireFatal("connection closed");
            // Fail outstanding requests.
            for (Map.Entry<Long, CompletableFuture<JsonNode>> e : pending.entrySet()) {
                e.getValue().completeExceptionally(new IllegalStateException("app-server closed"));
            }
            pending.clear();
        }
    }

    private void dispatch(String line) {
        JsonNode node;
        try {
            node = MAPPER.readTree(line);
        } catch (Exception e) {
            trace.failure("protocol_error", e);
            log.debug("[{}] unparseable line dropped: {}", label, truncate(line));
            return;
        }
        try {
            boolean hasId = node.has("id") && !node.get("id").isNull();
            boolean hasMethod = node.has("method") && !node.get("method").isNull();

            if (hasId && !hasMethod) {
                // Response to one of our requests.
                long id = node.get("id").asLong(-1);
                CompletableFuture<JsonNode> future = pending.remove(id);
                if (future != null) {
                    if (node.has("error") && !node.get("error").isNull()) {
                        future.completeExceptionally(new RpcException(node.get("error")));
                    } else {
                        future.complete(node.get("result"));
                    }
                }
                return;
            }

            if (hasMethod && hasId) {
                try {
                    if (onServerRequest != null) onServerRequest.accept(node);
                    else respondError(node.get("id"), -32601, "Unsupported server request: " + node.path("method").asText());
                } catch (RuntimeException error) {
                    log.warn("[{}] server request handler failed", label, error);
                    respondError(node.get("id"), -32603, "Client could not handle the request");
                }
                return;
            }

            if (hasMethod) {
                // Notification.
                if (onNotification != null) {
                    try {
                        onNotification.accept(node);
                    } catch (RuntimeException ex) {
                        log.warn("[{}] notification handler threw: {}", label, ex.toString());
                    }
                }
            }
        } catch (Exception e) {
            // A single bad message must never kill the reader.
            trace.failure("dispatch_error", e);
            log.debug("[{}] dispatch error: {}", label, e.toString());
        }
    }

    private void stderrLoop() {
        try (InputStream input = new BufferedInputStream(process.getErrorStream())) {
            String line;
            while ((line = trace.readLine(input, Integer.MAX_VALUE, "stderr")) != null) {
                if (!line.isBlank()) log.debug("[{}] stderr: {}", label, line);
            }
        } catch (Exception error) {
            trace.failure("stderr_error", error);
        } finally {
            trace.lifecycle("stderr_closed");
        }
    }

    private void fireFatal(String reason) {
        if (fatalFired.compareAndSet(false, true) && onFatal != null) {
            try {
                onFatal.accept(reason);
            } catch (RuntimeException ex) {
                log.warn("[{}] onFatal handler threw: {}", label, ex.toString());
            }
        }
    }

    private static String truncate(String s) {
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }

    /** Carries a JSON-RPC error payload from a failed request. */
    public static final class RpcException extends RuntimeException {
        public final transient JsonNode error;

        RpcException(JsonNode error) {
            super(error != null && error.has("message") ? error.get("message").asText() : "app-server error");
            this.error = error;
        }
    }

    /** Small helper for callers building params without importing Jackson directly. */
    public static ObjectNode obj() {
        return MAPPER.createObjectNode();
    }

    /** Build a single {@code {type:"text", text:...}} user-input array for turn/start & turn/steer. */
    public static com.fasterxml.jackson.databind.node.ArrayNode textInput(String text) {
        com.fasterxml.jackson.databind.node.ArrayNode arr = MAPPER.createArrayNode();
        ObjectNode item = arr.addObject();
        item.put("type", "text");
        item.put("text", text == null ? "" : text);
        return arr;
    }

}
