package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * Shared, headless Claude Code client over the Agent SDK's bidirectional NDJSON
 * protocol. One instance owns one native process; stdin stays open across turns.
 * All pipe I/O, handlers and event callbacks run off the calling/UI thread.
 *
 * <p>Configure, start, await initialization, then query or stream user messages.
 * No automatic reconnect or prompt replay: callers explicitly resume the confirmed
 * native session ID. A result ends a turn, not the connection; later task events,
 * transcript mirrors and prompt suggestions continue to arrive until close.
 *
 * <p>Events are ordered and bounded. Persist the full envelope in onEvent; an
 * exception there is fatal rather than silently dropping transcript data. Handlers
 * and control completions use separate workers, so a pending approval cannot block
 * the stdout reader. Callbacks must eventually return and honor cancellation.
 */
public final class ClaudeCodeClient implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ClaudeCodeOptions options;
    private final Listener listener;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong sequence = new AtomicLong();
    private final Object lifecycle = new Object();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, Incoming> incoming = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<JsonNode>> turns = new ConcurrentHashMap<>();
    private final java.util.Set<CompletableFuture<Void>> writes = ConcurrentHashMap.newKeySet();
    private final CompletableFuture<JsonNode> ready = new CompletableFuture<>();
    private final CompletableFuture<Void> terminated = new CompletableFuture<>();
    private final CompletableFuture<Void> launchFinished = new CompletableFuture<>();
    private final java.util.concurrent.ScheduledThreadPoolExecutor timer;
    private final java.util.Deque<String> stderrTail = new java.util.ArrayDeque<>();
    private final ExecutorService writer;
    private final ExecutorService events;
    private final ExecutorService callbacks;
    private final ExecutorService completions;
    private volatile Process process;
    private volatile Thread stdoutThread;
    private volatile Thread stderrThread;
    private final AgentTrace trace;
    private volatile BufferedWriter stdin;
    private volatile String sessionId;
    private volatile JsonNode initialization;
    private volatile JsonNode commands;
    private volatile Throwable failure;

    public interface Listener {
        default void onEvent(JsonNode event) throws Exception { }
        default void onStderr(String line) { }
        /** Serialized process/stdio observations, including internal controls and malformed frames.
         * Enqueue promptly; callbacks can run on the native reader/writer/start/close threads. */
        default void onTrace(JsonNode event) { }
        /** Cause is null only for an explicit close. Called once after queued events. */
        default void onClosed(Throwable cause) { }
    }

    @FunctionalInterface
    public interface Handler {
        /** Return null only to defer the answer; later call Request.respond/respondError. */
        CompletableFuture<JsonNode> handle(Request request) throws Exception;
    }

    /** Full request and a cancellation signal for permission, hook, MCP and dialog handlers. */
    public final class Request {
        private final Incoming owner;
        private Request(Incoming owner) { this.owner = owner; }
        public String id() { return owner.id; }
        public ObjectNode payload() { return owner.payload.deepCopy(); }
        public boolean isCancelled() { return owner.cancelled.get(); }
        public CompletableFuture<Void> cancellation() { return owner.cancellation.copy(); }
        /** False means cancelled, already answered, or closed. Never grants anything implicitly. */
        public boolean respond(JsonNode result) { return answer(owner, result, null); }
        public boolean respondError(String error) { return answer(owner, null, Objects.requireNonNull(error)); }
    }

    /** A native failed result, including usage, error subtype and the complete result envelope. */
    public static final class ResultException extends IOException {
        private final JsonNode result;
        public ResultException(JsonNode result) {
            super(resultError(result));
            this.result = result.deepCopy();
        }
        public JsonNode result() { return result.deepCopy(); }
    }

    private static final class Pending {
        final String subtype;
        final CompletableFuture<JsonNode> future = new CompletableFuture<>();
        Pending(String subtype) { this.subtype = subtype; }
    }
    private static final class Incoming {
        final String id;
        final ObjectNode payload;
        final AtomicBoolean answered = new AtomicBoolean();
        final AtomicBoolean cancelled = new AtomicBoolean();
        final CompletableFuture<Void> cancellation = new CompletableFuture<>();
        volatile Future<?> worker;
        volatile CompletableFuture<JsonNode> response;
        Incoming(String id, ObjectNode payload) { this.id = id; this.payload = payload.deepCopy(); }
    }

    public ClaudeCodeClient(ClaudeCodeOptions options, Listener listener) {
        this.options = Objects.requireNonNull(options).snapshot();
        this.listener = listener == null ? new Listener() { } : listener;
        this.trace = new AgentTrace(this.listener::onTrace);
        timer = new java.util.concurrent.ScheduledThreadPoolExecutor(1, threads("claude-timeout"));
        timer.setRemoveOnCancelPolicy(true);
        writer = queue("claude-writer", this.options.writeQueueSize());
        events = queue("claude-events", this.options.eventQueueSize());
        callbacks = Executors.newCachedThreadPool(threads("claude-handler"));
        completions = Executors.newCachedThreadPool(threads("claude-completion"));
    }
    public static ObjectNode object() { return JSON.createObjectNode(); }
    private static ThreadFactory threads(String prefix) {
        return new ThreadFactory() {
            private final AtomicLong ids = new AtomicLong();
            @Override public Thread newThread(Runnable action) {
                Thread thread = new Thread(action, prefix + "-" + ids.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }
        };
    }
    private static ExecutorService queue(String name, int capacity) {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity), threads(name), new ThreadPoolExecutor.AbortPolicy());
    }

    /** Starts once. The future means native initialize succeeded, not merely process spawn. */
    public CompletableFuture<JsonNode> start() {
        if (started.compareAndSet(false, true)) {
            if (!closed.get()) threads("claude-start").newThread(this::launch).start();
            else launchFinished.complete(null);
        }
        return ready.copy();
    }
    private void launch() {
        try {
            List<String> command = options.command();
            ProcessBuilder builder = new ProcessBuilder(nativeCommand(command));
            Map<String, String> environment = new java.util.LinkedHashMap<>();
            environment.put("CLAUDECODE", null);
            environment.put("CLAUDE_CODE_ENTRYPOINT", "sdk-java");
            if (options.directory() != null) {
                builder.directory(options.directory().toFile());
                builder.environment().put("PWD", options.directory().toAbsolutePath().normalize().toString());
                environment.put("PWD", builder.environment().get("PWD"));
            }
            // A child SDK process is not an interactive nested Claude session.
            builder.environment().remove("CLAUDECODE");
            builder.environment().put("CLAUDE_CODE_ENTRYPOINT", "sdk-java");
            for (var entry : options.environment().entrySet()) {
                if (entry.getValue() == null) builder.environment().remove(entry.getKey());
                else builder.environment().put(entry.getKey(), entry.getValue());
            }
            environment.putAll(options.environment());
            builder.redirectErrorStream(false);
            trace.launch(builder, command, environment);
            Process child = builder.start();
            synchronized (lifecycle) {
                process = child;
                trace.started(child);
                if (closed.get()) {
                    destroy(child);
                    trace.exited(child);
                    return;
                }
                stdin = new BufferedWriter(new OutputStreamWriter(child.getOutputStream(), StandardCharsets.UTF_8));
            }
            stdoutThread = threads("claude-stdout").newThread(this::readLoop);
            stderrThread = threads("claude-stderr").newThread(this::stderrLoop);
            stdoutThread.start();
            stderrThread.start();
            log.info("Claude Code process started, pid={}", child.pid());
            requestInternal(options.initializeRequest(), options.controlTimeout()).whenComplete(new BiConsumer<JsonNode, Throwable>() {
                @Override public void accept(JsonNode result, Throwable error) {
                    if (error != null) terminate(unwrap(error));
                    else if (options.initializeRequest().path("plugins").size() > 0 && !result.path("plugins_applied").asBoolean()) {
                        terminate(new IOException("Claude did not apply plugins supplied through initialize"));
                    } else {
                        initialization = result.deepCopy();
                        complete(ready, result.deepCopy(), null);
                    }
                }
            });
        } catch (Exception e) {
            trace.failure("launch_error", e);
            terminate(new IOException("Cannot start Claude Code: " + e.getMessage(), e));
        } finally {
            launchFinished.complete(null);
        }
    }
    /**
     * ProcessBuilder's Windows legacy mode does not escape quotes inside an argv
     * token. Encode CRT arguments in that mode without changing the JVM-wide
     * allowAmbiguousCommands property. Safe mode and Unix use ordinary argv.
     */
    private static List<String> nativeCommand(List<String> tokens) {
        if (!System.getProperty("os.name", "").startsWith("Windows")
                || "false".equalsIgnoreCase(System.getProperty("jdk.lang.Process.allowAmbiguousCommands", "true")))
            return tokens;
        List<String> encoded = new ArrayList<>();
        encoded.add(tokens.get(0));
        for (int i = 1; i < tokens.size(); i++) {
            StringBuilder argument = new StringBuilder("\"");
            int slashes = 0;
            for (char value : tokens.get(i).toCharArray()) {
                if (value == '\\') { slashes++; continue; }
                argument.append("\\".repeat(value == '"' ? slashes * 2 + 1 : slashes)).append(value);
                slashes = 0;
            }
            argument.append("\\".repeat(slashes * 2)).append('"');
            encoded.add(argument.toString());
        }
        return encoded;
    }

    public boolean isAlive() {
        Process child = process;
        return !closed.get() && child != null && child.isAlive();
    }
    public long processId() { Process child = process; return child == null ? -1 : child.pid(); }
    /** Null until a native event confirms the identity. */
    public String sessionId() { return sessionId; }
    public Throwable failure() { return failure; }
    /** Completes after owned process shutdown and delivery of all queued events/onClosed. */
    public CompletableFuture<Void> termination() { return terminated.copy(); }
    /** Last 32 stderr lines, capped per line; never mixed into protocol JSON or automatically logged. */
    public List<String> stderrTail() { synchronized (stderrTail) { return List.copyOf(stderrTail); } }
    public JsonNode initializationResult() { return initialization == null ? null : initialization.deepCopy(); }
    public JsonNode supportedCommands() {
        JsonNode value = commands != null ? commands : initialization == null ? null : initialization.get("commands");
        return value == null ? JSON.createArrayNode() : value.deepCopy();
    }
    public JsonNode supportedModels() { return initialField("models"); }
    public JsonNode supportedAgents() { return initialField("agents"); }
    public JsonNode accountInfo() { return initialField("account"); }
    private JsonNode initialField(String field) {
        return initialization == null ? JSON.nullNode() : initialization.path(field).deepCopy();
    }

    /** Typed text convenience; completion acknowledges the pipe write, not the model turn. */
    public CompletableFuture<Void> send(String text) { return send(userMessage(text)); }
    /** Complete native user envelope: text/images/documents/tool results, UUID, priority, origin, shouldQuery. */
    public CompletableFuture<Void> send(ObjectNode message) {
        if (!ready.isDone() || ready.isCompletedExceptionally())
            return CompletableFuture.failedFuture(new IllegalStateException("Claude Code has not initialized"));
        if (!"user".equals(message.path("type").asText()) || !"user".equals(message.path("message").path("role").asText()))
            return CompletableFuture.failedFuture(new IllegalArgumentException("Expected a native user message"));
        ObjectNode copy = message.deepCopy();
        if (!copy.has("parent_tool_use_id")) copy.putNull("parent_tool_use_id");
        if (!copy.has("uuid")) copy.put("uuid", UUID.randomUUID().toString());
        if (!copy.has("session_id")) copy.put("session_id", sessionId == null ? "" : sessionId);
        return write(copy);
    }
    public static ObjectNode userMessage(String text) {
        ObjectNode message = object().put("type", "user");
        message.putObject("message").put("role", "user").put("content", Objects.requireNonNull(text));
        message.putNull("parent_tool_use_id");
        message.put("uuid", UUID.randomUUID().toString());
        return message;
    }
    /**
     * Convenience for a UUID-correlated foreground turn. Modern CLI result UUIDs
     * distinguish queued user turns from unrelated background continuations.
     * A timeout does not replay or silently interrupt the native turn.
     */
    public CompletableFuture<JsonNode> query(String text, Duration timeout) {
        return query(userMessage(text), timeout);
    }
    public CompletableFuture<JsonNode> query(ObjectNode message, Duration timeout) {
        ClaudeCodeOptions.positive(timeout);
        ObjectNode copy = message.deepCopy();
        if (copy.path("shouldQuery").isBoolean() && !copy.path("shouldQuery").asBoolean())
            return CompletableFuture.failedFuture(new IllegalArgumentException("A transcript-only append does not produce a turn result"));
        String uuid = copy.path("uuid").asText("");
        if (uuid.isBlank()) { uuid = UUID.randomUUID().toString(); copy.put("uuid", uuid); }
        final String key = uuid;
        CompletableFuture<JsonNode> result = new CompletableFuture<>();
        if (turns.size() >= 256) return CompletableFuture.failedFuture(new IOException("Too many pending Claude turns"));
        if (turns.putIfAbsent(key, result) != null)
            return CompletableFuture.failedFuture(new IllegalArgumentException("A query with that UUID is already pending"));
        deadline(result, timeout).whenComplete(new BiConsumer<JsonNode, Throwable>() {
            @Override public void accept(JsonNode value, Throwable error) { turns.remove(key, result); }
        });
        send(copy).whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void ignored, Throwable error) {
                if (error != null) complete(result, null, unwrap(error));
            }
        });
        return result;
    }

    /** Exact native control fields. Unknown/new capabilities remain available and errors remain explicit. */
    public CompletableFuture<JsonNode> request(String subtype, ObjectNode fields) {
        return request(subtype, fields, options.controlTimeout());
    }
    public CompletableFuture<JsonNode> request(String subtype, ObjectNode fields, Duration timeout) {
        if (!ready.isDone() || ready.isCompletedExceptionally())
            return CompletableFuture.failedFuture(new IllegalStateException("Claude Code has not initialized"));
        ObjectNode payload = fields == null ? object() : fields.deepCopy();
        payload.put("subtype", Objects.requireNonNull(subtype));
        return requestInternal(payload, timeout);
    }
    private CompletableFuture<JsonNode> requestInternal(ObjectNode payload, Duration timeout) {
        ClaudeCodeOptions.positive(timeout);
        if (!isAlive()) return CompletableFuture.failedFuture(new IOException("Claude Code is closed"));
        if (pending.size() >= 256) return CompletableFuture.failedFuture(new IOException("Too many pending Claude control requests"));
        String id = "java-" + sequence.incrementAndGet() + "-" + UUID.randomUUID();
        Pending entry = new Pending(payload.path("subtype").asText());
        pending.put(id, entry);
        deadline(entry.future, timeout).whenComplete(new BiConsumer<JsonNode, Throwable>() {
            @Override public void accept(JsonNode result, Throwable error) {
                pending.remove(id, entry);
                if (error instanceof TimeoutException || entry.future.isCancelled())
                    write(object().put("type", "control_cancel_request").put("request_id", id));
            }
        });
        ObjectNode envelope = object().put("type", "control_request").put("request_id", id);
        envelope.set("request", payload.deepCopy());
        write(envelope).whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void ignored, Throwable error) {
                if (error != null) complete(entry.future, null, unwrap(error));
            }
        });
        return entry.future;
    }
    public CompletableFuture<JsonNode> reinitialize() {
        CompletableFuture<JsonNode> result = request("initialize", options.initializeRequest());
        result.whenComplete(new BiConsumer<JsonNode, Throwable>() {
            @Override public void accept(JsonNode value, Throwable error) {
                if (error == null) initialization = value.deepCopy();
            }
        });
        return result;
    }

    public CompletableFuture<JsonNode> interrupt() { return request("interrupt", null); }
    public CompletableFuture<JsonNode> interrupt(boolean cancelQueued) { return request("interrupt", object().put("cancel_queued", cancelQueued)); }
    public CompletableFuture<JsonNode> setModel(String model) { return request("set_model", object().put("model", model)); }
    public CompletableFuture<JsonNode> setPermissionMode(String mode) { return request("set_permission_mode", object().put("mode", mode)); }
    public CompletableFuture<JsonNode> setMcpPermissionModeOverride(String server, String mode) {
        return request("set_mcp_permission_mode_override", object().put("serverName", server).put("mode", mode));
    }
    public CompletableFuture<JsonNode> setMaxThinkingTokens(Integer tokens, String display) {
        return request("set_max_thinking_tokens", object().put("max_thinking_tokens", tokens).put("thinking_display", display));
    }
    public CompletableFuture<JsonNode> applyFlagSettings(ObjectNode settings) {
        return request("apply_flag_settings", object().set("settings", settings));
    }
    public CompletableFuture<JsonNode> updateSettings(ObjectNode settings) {
        return request("update_settings", object().put("source", "localSettings").set("settings", settings));
    }
    public CompletableFuture<JsonNode> getSettings() { return request("get_settings", null); }
    public CompletableFuture<JsonNode> getHooksListing() { return request("get_hooks_listing", null); }
    public CompletableFuture<JsonNode> listPermissionRules() { return request("list_permission_rules", null); }
    public CompletableFuture<JsonNode> getBinaryVersion() { return request("get_binary_version", null); }
    public CompletableFuture<JsonNode> listModels() { return request("list_models", null); }
    public CompletableFuture<JsonNode> getContextUsage(String detail) {
        ObjectNode fields = object();
        if (detail != null) fields.put("detail", detail);
        return request("get_context_usage", fields);
    }
    public CompletableFuture<JsonNode> getSessionCost() { return request("get_session_cost", null); }
    /** Native experimental API; its response schema may change. */
    public CompletableFuture<JsonNode> getUsage(boolean skipBehaviors) { return request("get_usage", object().put("skip_behaviors", skipBehaviors)); }
    public CompletableFuture<JsonNode> readFile(String path, Integer maxBytes, String encoding) {
        ObjectNode fields = object().put("path", path);
        if (maxBytes != null) fields.put("max_bytes", maxBytes);
        if (encoding != null) fields.put("encoding", encoding);
        return request("read_file", fields);
    }
    public CompletableFuture<JsonNode> fileSuggestions(String query) { return request("file_suggestions", object().put("query", query)); }
    public CompletableFuture<JsonNode> seedReadState(String path, double mtime) {
        return request("seed_read_state", object().put("path", path).put("mtime", mtime));
    }
    public CompletableFuture<JsonNode> rewindFiles(String userMessageId, boolean dryRun) {
        return request("rewind_files", object().put("user_message_id", userMessageId).put("dry_run", dryRun));
    }
    public CompletableFuture<JsonNode> mcpServerStatus() { return request("mcp_status", null); }
    public CompletableFuture<JsonNode> reconnectMcpServer(String name) { return request("mcp_reconnect", object().put("serverName", name)); }
    public CompletableFuture<JsonNode> toggleMcpServer(String name, boolean enabled) {
        return request("mcp_toggle", object().put("serverName", name).put("enabled", enabled));
    }
    /** Replace the session's dynamic external MCP servers; {} removes that set. */
    public CompletableFuture<JsonNode> setMcpServers(ObjectNode servers) {
        return request("mcp_set_servers", object().set("servers", servers));
    }
    /** Call an external MCP server tool. The CLI does not support mcp_call for SDK-hosted servers. */
    public CompletableFuture<JsonNode> callMcpTool(String tool, ObjectNode arguments) {
        return request("mcp_call", object().put("tool", tool).set("arguments", arguments));
    }
    public CompletableFuture<JsonNode> reloadPlugins(Boolean holdOnCacheImpact) {
        ObjectNode fields = object();
        if (holdOnCacheImpact != null) fields.put("hold_on_cache_impact", holdOnCacheImpact);
        return request("reload_plugins", fields);
    }
    public CompletableFuture<JsonNode> reloadSkills() { return request("reload_skills", null); }
    public CompletableFuture<JsonNode> reloadOutputStyles() { return request("reload_output_styles", null); }
    public CompletableFuture<JsonNode> stopTask(String taskId) { return request("stop_task", object().put("task_id", taskId)); }
    public CompletableFuture<JsonNode> backgroundTasks(String toolUseId) {
        ObjectNode fields = object();
        if (toolUseId != null) fields.put("tool_use_id", toolUseId);
        return request("background_tasks", fields);
    }
    public CompletableFuture<JsonNode> cancelQueuedMessage(String uuid) {
        return request("cancel_async_message", object().put("message_uuid", uuid));
    }
    public CompletableFuture<JsonNode> renameSession(String title) {
        return request("rename_session", object().put("title", title).put("source", "host"));
    }
    public CompletableFuture<JsonNode> setColor(String color) { return request("set_color", object().put("color", color)); }
    public CompletableFuture<JsonNode> registerRepoRoot(String directory, boolean reloadInstructions, boolean reloadPlugins, boolean reloadSkills) {
        return request("register_repo_root", object().put("directory", directory).put("reload_claude_md", reloadInstructions)
                .put("reload_plugins", reloadPlugins).put("reload_skills", reloadSkills));
    }

    private CompletableFuture<Void> write(ObjectNode envelope) {
        return write(envelope, null);
    }
    private CompletableFuture<Void> write(ObjectNode envelope, Incoming guard) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        if (closed.get()) return CompletableFuture.failedFuture(new IOException("Claude Code is closed"));
        final String line = envelope.toString();
        if (line.getBytes(StandardCharsets.UTF_8).length > options.maxLineBytes())
            return CompletableFuture.failedFuture(new IOException("Outgoing Claude frame exceeds maxLineBytes"));
        writes.add(result);
        try {
            writer.execute(new Runnable() {
                @Override public void run() {
                    long attempt = 0;
                    try {
                        if (guard != null && guard.cancelled.get()) throw new CancellationException("Native request cancelled");
                        if (closed.get() || stdin == null) throw new IOException("Claude Code is closed");
                        String frame = line + System.lineSeparator();
                        attempt = trace.writing(frame);
                        stdin.write(frame);
                        stdin.flush();
                        trace.written(attempt);
                        complete(result, null, null);
                    } catch (Exception e) {
                        if (attempt != 0) trace.writeFailed(attempt, e);
                        complete(result, null, e);
                        if (!(e instanceof CancellationException)) terminate(new IOException("Claude Code stdin write failed", e));
                    } finally { writes.remove(result); }
                }
            });
        } catch (RejectedExecutionException e) {
            writes.remove(result);
            complete(result, null, new IOException("Claude Code write queue is full or closed", e));
        }
        return result;
    }

    private void readLoop() {
        try (InputStream input = new BufferedInputStream(process.getInputStream())) {
            String line;
            while ((line = trace.readLine(input, options.maxLineBytes(), "stdout")) != null) {
                if (line.isBlank()) continue;
                JsonNode message = JSON.readTree(line);
                if (!(message instanceof ObjectNode object) || !message.path("type").isTextual())
                    throw new IOException("Claude Code emitted a non-object or untyped protocol frame");
                dispatch(object);
            }
            if (!closed.get()) {
                Process child = process;
                boolean exited = child.waitFor(500, TimeUnit.MILLISECONDS);
                throw new IOException("Claude Code stdout ended" + (exited ? " (exit " + child.exitValue() + ")" : " while the process was still running"));
            }
        } catch (Exception e) {
            trace.failure("stdout_error", e);
            if (!closed.get()) terminate(new IOException("Claude Code protocol failed: " + e.getMessage(), e));
        } finally {
            trace.lifecycle("stdout_closed");
        }
    }
    private void stderrLoop() {
        try (InputStream input = new BufferedInputStream(process.getErrorStream())) {
            String line;
            while ((line = trace.readLine(input, options.maxLineBytes(), "stderr")) != null) {
                final String captured = line;
                synchronized (stderrTail) {
                    if (stderrTail.size() == 32) stderrTail.removeFirst();
                    stderrTail.addLast(line.length() > 2048 ? line.substring(line.length() - 2048) : line);
                }
                event(new Runnable() {
                    @Override public void run() { listener.onStderr(captured); }
                });
            }
        } catch (Exception e) {
            trace.failure("stderr_error", e);
            if (!closed.get()) terminate(new IOException("Claude Code stderr read failed", e));
        } finally {
            trace.lifecycle("stderr_closed");
        }
    }
    private void dispatch(ObjectNode message) throws IOException {
        String type = message.path("type").asText();
        switch (type) {
            case "control_response" -> {
                JsonNode response = message.path("response");
                Pending entry = pending.remove(response.path("request_id").asText());
                if (entry == null) return; // A response may arrive after timeout/cancellation.
                String subtype = response.path("subtype").asText();
                if ("success".equals(subtype)) {
                    JsonNode result = response.has("response") ? response.get("response").deepCopy() : object();
                    complete(entry.future, result, null);
                } else if ("error".equals(subtype)) {
                    complete(entry.future, null, new IOException("Claude control " + entry.subtype + ": " + response.path("error").asText("Unknown error")));
                } else {
                    complete(entry.future, null, new IOException("Malformed Claude control response"));
                    throw new IOException("Malformed Claude control response subtype");
                }
                if ("initialize".equals(entry.subtype)) {
                    for (JsonNode request : response.path("pending_permission_requests")) receiveRequest((ObjectNode) request);
                    for (JsonNode request : response.path("pending_user_dialog_requests")) receiveRequest((ObjectNode) request);
                }
            }
            case "control_request" -> receiveRequest(message);
            case "control_cancel_request" -> {
                Incoming request = incoming.remove(message.path("request_id").asText());
                if (request != null) cancel(request);
            }
            default -> event(new Runnable() {
                @Override public void run() {
                    try {
                        boolean root = !message.hasNonNull("parent_tool_use_id");
                        if (root && "conversation_reset".equals(type) && message.hasNonNull("new_conversation_id"))
                            sessionId = message.path("new_conversation_id").asText();
                        else if (root && (("system".equals(type) && "init".equals(message.path("subtype").asText()))
                                || (sessionId == null && "result".equals(type) && !isErrorResult(message)))
                                && message.hasNonNull("session_id") && !message.path("session_id").asText().isBlank())
                            sessionId = message.path("session_id").asText();
                        if ("system".equals(type) && "commands_changed".equals(message.path("subtype").asText()))
                            commands = message.path("commands").deepCopy();
                        listener.onEvent(message.deepCopy());
                        if ("result".equals(type)) finishTurn(message);
                    } catch (Throwable e) {
                        terminate(new IOException("Claude event listener failed; transcript delivery stopped", e));
                    }
                }
            });
        }
    }

    private void receiveRequest(ObjectNode envelope) throws IOException {
        String id = envelope.path("request_id").asText("");
        if (id.isBlank() || !(envelope.get("request") instanceof ObjectNode payload) || !payload.path("subtype").isTextual())
            throw new IOException("Malformed incoming Claude control request");
        Incoming request = new Incoming(id, payload);
        if (incoming.putIfAbsent(id, request) != null) return; // Reinitialize may redeliver an outstanding approval.
        if (incoming.size() > 256) { incoming.remove(id, request); throw new IOException("Too many incoming Claude requests"); }
        try {
            request.worker = callbacks.submit(new Runnable() {
                @Override public void run() {
                    if (request.cancelled.get() || closed.get()) return;
                    try {
                        String subtype = payload.path("subtype").asText();
                        Handler handler = switch (subtype) {
                            case "hook_callback" -> options.hookHandlers().get(payload.path("callback_id").asText());
                            case "mcp_message" -> options.mcpHandlers().get(payload.path("server_name").asText());
                            default -> options.handlers().get(subtype);
                        };
                        if (handler == null) {
                            switch (subtype) {
                                case "can_use_tool" -> answer(request, deny("No host permission handler is configured", false), null);
                                case "elicitation" -> answer(request, object().put("action", "decline"), null);
                                case "request_user_dialog" -> { /* Native default/deadline applies when no renderer is declared. */ }
                                default -> answer(request, null, "Unsupported Claude control request: " + subtype);
                            }
                            return;
                        }
                        CompletableFuture<JsonNode> response = handler.handle(new Request(request));
                        request.response = response;
                        if (response == null) return;
                        if (request.cancelled.get()) { response.cancel(true); return; }
                        response.whenComplete(new BiConsumer<JsonNode, Throwable>() {
                            @Override public void accept(JsonNode result, Throwable error) {
                                if (request.cancelled.get()) return;
                                if (error != null) { answer(request, null, unwrap(error).toString()); return; }
                                if ("mcp_message".equals(subtype)) {
                                    ObjectNode wrapper = object();
                                    wrapper.set("mcp_response", result == null ? object().put("jsonrpc", "2.0").set("result", object()) : result.deepCopy());
                                    answer(request, wrapper, null);
                                } else if (result != null) answer(request, result, null);
                            }
                        });
                    } catch (Throwable e) { answer(request, null, e.toString()); }
                }
            });
            if (request.cancelled.get()) request.worker.cancel(true);
        } catch (RejectedExecutionException e) { incoming.remove(id, request); cancel(request); }
    }

    private boolean answer(Incoming request, JsonNode result, String error) {
        if (closed.get() || request.cancelled.get() || !request.answered.compareAndSet(false, true)) return false;
        if (error == null && "can_use_tool".equals(request.payload.path("subtype").asText())) {
            if (result == null || !result.isObject() || !List.of("allow", "deny").contains(result.path("behavior").asText()))
                error = "Permission handler must return allow or deny";
            else {
                ObjectNode permission = result.deepCopy();
                if ("allow".equals(permission.path("behavior").asText()) && !permission.has("updatedInput"))
                    permission.set("updatedInput", request.payload.path("input").deepCopy());
                result = permission;
            }
        }
        ObjectNode envelope = object().put("type", "control_response");
        ObjectNode response = envelope.putObject("response").put("request_id", request.id);
        if (error == null) {
            response.put("subtype", "success");
            response.set("response", result == null ? object() : result.deepCopy());
        } else response.put("subtype", "error").put("error", error);
        write(envelope, request).whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void ignored, Throwable failure) {
                incoming.remove(request.id, request);
                if (failure != null && !closed.get() && !request.cancelled.get())
                    terminate(new IOException("Could not reply to Claude control request", unwrap(failure)));
            }
        });
        return true;
    }
    private void cancel(Incoming request) {
        request.cancelled.set(true);
        complete(request.cancellation, null, null);
        Future<?> worker = request.worker;
        if (worker != null) worker.cancel(true);
        CompletableFuture<JsonNode> response = request.response;
        if (response != null) completion(new Runnable() {
            @Override public void run() { response.cancel(true); }
        });
    }
    public static ObjectNode allow(JsonNode updatedInput, JsonNode updatedPermissions) {
        ObjectNode result = object().put("behavior", "allow");
        if (updatedInput != null) result.set("updatedInput", updatedInput.deepCopy());
        if (updatedPermissions != null) result.set("updatedPermissions", updatedPermissions.deepCopy());
        return result;
    }
    public static ObjectNode deny(String message, boolean interrupt) {
        return object().put("behavior", "deny").put("message", Objects.requireNonNull(message)).put("interrupt", interrupt);
    }
    public static boolean isErrorResult(JsonNode message) {
        return "result".equals(message.path("type").asText()) &&
                (message.path("is_error").asBoolean() || !"success".equals(message.path("subtype").asText()));
    }
    private static String resultError(JsonNode result) {
        List<String> errors = new ArrayList<>();
        for (JsonNode error : result.path("errors")) if (error.isTextual()) errors.add(error.asText());
        if (!errors.isEmpty()) return String.join("; ", errors);
        String text = result.path("result").asText("");
        return text.isBlank() ? "Claude result: " + result.path("subtype").asText("unknown") : text;
    }
    private void finishTurn(JsonNode result) {
        if (result.hasNonNull("parent_tool_use_id")) return;
        List<String> ids = new ArrayList<>();
        if (result.hasNonNull("user_message_uuid")) ids.add(result.path("user_message_uuid").asText());
        for (JsonNode id : result.path("user_message_uuids")) ids.add(id.asText());
        for (String id : ids) {
            CompletableFuture<JsonNode> turn = turns.remove(id);
            if (turn != null) complete(turn, result.deepCopy(), isErrorResult(result) ? new ResultException(result) : null);
        }
    }

    private void event(Runnable action) {
        synchronized (events) {
            if (closed.get()) return;
            try {
                events.execute(new Runnable() {
                    @Override public void run() {
                        try { action.run(); }
                        catch (Throwable e) { terminate(new IOException("Claude event callback failed", e)); }
                    }
                });
            } catch (RejectedExecutionException e) {
                terminate(new IOException("Claude event queue is full; refusing to lose transcript events", e));
            }
        }
    }
    private <T> CompletableFuture<T> deadline(CompletableFuture<T> future, Duration timeout) {
        try {
            java.util.concurrent.ScheduledFuture<?> alarm = timer.schedule(new Runnable() {
                @Override public void run() { complete(future, null, new TimeoutException("Claude request timed out after " + timeout)); }
            }, timeout.toMillis(), TimeUnit.MILLISECONDS);
            future.whenComplete(new BiConsumer<T, Throwable>() {
                @Override public void accept(T value, Throwable error) { alarm.cancel(false); }
            });
        } catch (RejectedExecutionException e) {
            complete(future, null, new IOException("Claude Code client closed", e));
        }
        return future;
    }

    private <T> void complete(CompletableFuture<T> future, T value, Throwable error) {
        Runnable action = new Runnable() {
            @Override public void run() {
                if (error == null) future.complete(value); else future.completeExceptionally(error);
            }
        };
        completion(action);
    }
    private void completion(Runnable action) {
        try { completions.execute(action); }
        catch (RejectedExecutionException e) { threads("claude-final-completion").newThread(action).start(); }
    }
    private static Throwable unwrap(Throwable error) {
        while ((error instanceof CompletionException || error instanceof java.util.concurrent.ExecutionException) && error.getCause() != null)
            error = error.getCause();
        return error;
    }
    @Override public void close() { terminate(null); }
    private void terminate(Throwable cause) {
        if (!closed.compareAndSet(false, true)) return;
        failure = cause;
        if (cause == null) trace.lifecycle("close_requested");
        else trace.failure("connection_error", cause);
        IOException error = new IOException(cause == null ? "Claude Code client closed" : "Claude Code connection failed", cause);
        complete(ready, null, error);
        for (Pending entry : pending.values()) complete(entry.future, null, error);
        pending.clear();
        for (CompletableFuture<JsonNode> turn : turns.values()) complete(turn, null, error);
        turns.clear();
        for (CompletableFuture<Void> write : writes) complete(write, null, error);
        writes.clear();
        for (Incoming request : incoming.values()) cancel(request);
        incoming.clear();
        timer.shutdownNow();
        writer.shutdownNow();
        callbacks.shutdownNow();
        synchronized (lifecycle) {
            if (process != null) destroy(process);
        }
        // Serialize the final callback with event submission; it must be last.
        synchronized (events) {
            try {
                events.execute(new Runnable() {
                    @Override public void run() { notifyClosed(cause); }
                });
            } catch (RejectedExecutionException e) {
                events.shutdown();
                threads("claude-close-notification").newThread(new Runnable() {
                    @Override public void run() {
                        try { events.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS); }
                        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        notifyClosed(cause);
                    }
                }).start();
            }
            events.shutdown();
        }
        completions.shutdown();
        if (cause != null) log.warn("Claude Code connection failed: {}", cause.toString());
    }
    private void notifyClosed(Throwable cause) {
        if (started.get() && !launchFinished.isDone()) {
            launchFinished.whenComplete(new BiConsumer<Void, Throwable>() {
                @Override public void accept(Void ignored, Throwable error) { notifyClosed(cause); }
            });
            return;
        }
        // Readers capture directly, so drain them before the owner flushes and releases storage.
        try {
            if (stdoutThread != null && stdoutThread != Thread.currentThread()) stdoutThread.join(5000);
            if (stderrThread != null && stderrThread != Thread.currentThread()) stderrThread.join(5000);
            writer.awaitTermination(5, TimeUnit.SECONDS);
            trace.exited(process);
            trace.lifecycle("closed");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            trace.failure("close_error", error);
        }
        try { listener.onClosed(cause); }
        catch (Throwable e) { log.warn("Claude close listener failed", e); }
        finally { terminated.complete(null); }
    }
    private static void destroy(Process child) {
        List<ProcessHandle> descendants = child.descendants().toList();
        try {
            // Kill before closing the pipe: close can otherwise block behind a stalled writer.
            child.destroy();
            if (!child.waitFor(400, TimeUnit.MILLISECONDS)) child.destroyForcibly();
            for (ProcessHandle descendant : descendants) if (descendant.isAlive()) descendant.destroyForcibly();
            child.waitFor(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            child.destroyForcibly();
            for (ProcessHandle descendant : descendants) if (descendant.isAlive()) descendant.destroyForcibly();
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }
}
