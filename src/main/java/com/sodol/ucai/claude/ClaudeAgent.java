package com.sodol.ucai.claude;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.subapps.headless_rider.ClaudeCodeClient;
import com.sodol.japp.subapps.headless_rider.ClaudeCodeOptions;
import com.sodol.ucai.session.SessionMcpServer;
import com.sodol.ucai.session.SessionAgent;
import com.sodol.ucai.session.SessionInterruption;
import java.util.concurrent.CancellationException;
import com.sodol.ucai.session.SessionConfig;
import com.sodol.ucai.session.SessionDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** PostgreSQL-backed Claude driver shared by the UI and HTTP API. Never replays input. */
public final class ClaudeAgent implements SessionAgent {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private final ClaudeStore store;
    private final UUID sessionId;
    private final Listener listener;
    private final List<String> command;
    private final com.sodol.ucai.session.AgentHomes homes;
    private final BooleanSupplier channelServer;
    private final ExecutorService control = executor("ucai-claude-control");
    private final ExecutorService writer = executor("ucai-claude-events");
    private final ConcurrentLinkedQueue<ClaudeStore.Write> journal = new ConcurrentLinkedQueue<>();
    private final Map<String, ClaudeCodeClient.Request> requests = new ConcurrentHashMap<>();
    private final Set<String> turns = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean submitting = new AtomicBoolean();
    private final AtomicBoolean drainQueued = new AtomicBoolean();
    private final Object lifecycle = new Object();
    private final SessionInterruption interruption = new SessionInterruption();
    private final ThreadLocal<Long> nativeGeneration = new ThreadLocal<>();
    private final java.util.concurrent.atomic.AtomicInteger nativePending = new java.util.concurrent.atomic.AtomicInteger();
    private volatile ClaudeStore.Data data;
    private volatile ClaudeCodeClient client;
    private volatile Connection lease;
    private volatile boolean closed, closing, persistenceFailed;
    private CompletableFuture<Boolean> closeResult;
    private volatile SessionMcpServer mcp;
    private volatile boolean interrupted;
    private volatile boolean channelActive;
    private boolean ownedInput;

    public ClaudeAgent(ClaudeStore store, UUID id, Listener listener, List<String> command) {
        this(store, id, listener, command, new com.sodol.ucai.session.AgentHomes(), () -> true);
    }

    /** channelServer is read on each connection, like the agent homes. */
    public ClaudeAgent(ClaudeStore store, UUID id, Listener listener, List<String> command,
                       com.sodol.ucai.session.AgentHomes homes, BooleanSupplier channelServer) {
        this.homes = homes;
        this.channelServer = channelServer;
        this.store = store;
        sessionId = id;
        this.listener = listener;
        this.command = command == null ? null : List.copyOf(command);
    }
    private static ExecutorService executor(final String name) {
        return Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override public Thread newThread(Runnable work) {
                Thread thread = new Thread(work, name);
                thread.setDaemon(true);
                return thread;
            }
        });
    }
    @Override public boolean isClosed() { return closed; }
    @Override public boolean isActive() { return channelActive || submitting.get() || !turns.isEmpty() || nativePending.get() > 0 || interruption.isStopping(); }
    @Override public boolean hasPendingRequest(JsonNode id) { return requests.containsKey(id.asText()); }

    @Override public CompletableFuture<Void> open() {
        return submit(new Work() {
            @Override public void run() throws Exception { load(); }
        });
    }
    private void load() throws Exception {
        data = store.load(sessionId);
        try {
            reserveInput();
            listener.loaded(data, true);
            listener.status(nativeGeneration.get() == null ? "Ready · Claude Code starts when you send" : "Preparing Claude Code…",
                    nativeGeneration.get() != null);
        } catch (Exception error) {
            listener.loaded(data, false);
            throw error;
        }
    }
    private void reserveInput() throws Exception {
        if (lease != null && !lease.isClosed() && lease.isValid(5)) return;
        if (lease != null) {
            // Do not keep native work running after losing exclusive ownership.
            stopProcess();
            try { lease.close(); } catch (Exception error) { log.debug("Closing expired Claude input lease", error); }
            lease = null;
        }
        lease = store.acquire(sessionId);
        ownedInput = true;
    }
    @Override public CompletableFuture<Void> connect() {
        return submitNative(new Work() {
            @Override public void run() throws Exception { ensureConnected(); }
        });
    }
    private void ensureConnected() throws Exception {
        checkInterrupted();
        try {
            if (data == null) load();
            reserveInput();
            flushRecords();
            data = store.load(sessionId);
            if (data.session().effectiveArchived()) throw new IllegalStateException("Restore this session before continuing it.");
            Path directory = SessionDirectory.require(data.session().workingDirectory());
            if (client != null && client.isAlive()) return;
            stopProcess();
            String nativeId = store.reserveNativeId(sessionId);
            data = store.load(sessionId);
            ClaudeCodeOptions options = data.config().options(directory);
            if (data.resumeRequired()) options.resume(nativeId); else options.sessionId(nativeId);
            if (command != null) options.executable(command);
            for (var entry : homes.environment(com.sodol.ucai.session.AgentType.CLAUDE, data.config().agentHome).entrySet())
                options.environment(entry.getKey(), entry.getValue());
            checkInterrupted();
            interrupted = false;
            if (data.config().mcpEnabled) {
                boolean channel = data.config().usesChannel(channelServer.getAsBoolean());
                mcp = new SessionMcpServer(directory.toString(), data.config(), listener, channel);
                mcp.start();
                ObjectNode servers = data.config().mcpServers == null ? obj() : data.config().mcpServers.deepCopy();
                servers.putObject("ucai").put("type", "http").put("url", mcp.url());
                if (channel) {
                    servers.set("hr-channel", mcp.channelServerConfig());
                    options.option("dangerously-load-development-channels", "server:hr-channel");
                }
                options.mcpServers(servers);
            }
            options.permissionHandler(this::request).elicitationHandler(this::request);
            listener.status(data.resumeRequired() ? "Resuming Claude Code…" : "Starting Claude Code…", true);
            client = new ClaudeCodeClient(options, new ClaudeCodeClient.Listener() {
                @Override public void onTrace(JsonNode observation) { trace(observation); }
                @Override public void onEvent(JsonNode event) throws Exception { incoming(event); }
                @Override public void onStderr(String line) { log.debug("Claude session {} stderr: {}", sessionId, line); }
                @Override public void onClosed(Throwable error) {
                    if (client == null || closing || closed || interrupted || interruption.isStopping()) return;
                    turns.clear();
                    channelActive = false;
                    clearRequests();
                    record("local", event("ucai/error", obj().put("message",
                            "Claude Code disconnected" + (error == null ? "" : ": " + message(error)))));
                    persistState("disconnected");
                    publishStatus("Connected");
                }
            });
            checkInterrupted();
            record("local", event("ucai/modelSettings", obj().put("model", data.config().model).put("effort", data.config().effort)));
            flushRecords();
            checkInterrupted();
            awaitNative(client.start(), 65000);
            checkInterrupted();
            store.state(sessionId, "idle");
            listener.loaded(data, true);
            publishStatus("Connected");
        } catch (Exception error) {
            stopProcess();
            throw error;
        }
    }

    @Override public CompletableFuture<Void> sendAsync(final String submissionId, final String text, final List<Path> files) {
        if (!submitting.compareAndSet(false, true))
            return CompletableFuture.failedFuture(new IllegalStateException("Another submission is in progress."));
        final List<Path> attachments = List.copyOf(files);
        return submitNative(new Work() {
            @Override public void run() throws Exception {
                boolean attempted = false;
                try {
                    ObjectNode input = input(submissionId, text, attachments);
                    ensureConnected();
                    // Both identity and intent are durable before the pipe can accept the prompt.
                    record("local", event("ucai/submission", input));
                    flushRecords();
                    store.requireResume(sessionId);
                    store.state(sessionId, "running");
                    turns.add(submissionId);
                    attempted = true;
                    checkInterrupted();
                    awaitNative(client.send(input), 30000);
                    store.saveDraft(sessionId, emptyDraft());
                    listener.sent(submissionId);
                    publishStatus("Connected");
                } catch (Exception error) {
                    if (attempted) record("local", event("ucai/submissionFailed",
                            obj().put("id", submissionId).put("message", message(error))));
                    stopProcess();
                    throw error;
                }
            }
        }).whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void value, Throwable error) { submitting.set(false); }
        });
    }

    @Override public CompletableFuture<Void> pushChannel(final String text) {
        return submitNative(new Work() {
            @Override public void run() throws Exception {
                if (text == null || text.isBlank()) throw new IllegalArgumentException("Enter a channel message.");
                if (client == null || !client.isAlive() || mcp == null || !mcp.hasChannel())
                    throw new IllegalStateException("Connect Claude with its MCP channel enabled before pushing a message.");
                reserveInput();
                record("local", event("ucai/channel", obj().put("text", text)));
                flushRecords();
                store.requireResume(sessionId);
                store.state(sessionId, "running");
                checkInterrupted();
                channelActive = true;
                try { mcp.pushChannel(text); }
                catch (RuntimeException error) { channelActive = false; throw error; }
                listener.status("Channel message queued", true);
            }
        });
    }

    public static ObjectNode input(String id, String text, List<Path> files) throws Exception {
        UUID.fromString(id);
        if ((text == null || text.isBlank()) && files.isEmpty()) throw new IllegalArgumentException("Enter text or attach a file.");
        ObjectNode message = ClaudeCodeClient.userMessage(text == null ? "" : text).put("uuid", id);
        ArrayNode content = obj().putArray("content");
        if (text != null && !text.isEmpty()) content.addObject().put("type", "text").put("text", text);
        long total = 0;
        for (Path file : files) {
            if (!file.isAbsolute() || !Files.isRegularFile(file)) throw new IllegalArgumentException("Attachment not found: " + file);
            String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
            String media = name.endsWith(".png") ? "image/png" : name.matches(".*\\.jpe?g$") ? "image/jpeg"
                    : name.endsWith(".gif") ? "image/gif" : name.endsWith(".webp") ? "image/webp" : null;
            if (media == null) content.addObject().put("type", "text").put("text", "Attached file: " + file.normalize());
            else {
                total += Files.size(file);
                if (total > 8 * 1024 * 1024) throw new IllegalArgumentException("Image attachments exceed 8 MiB.");
                content.addObject().put("type", "image").putObject("source").put("type", "base64")
                        .put("media_type", media).put("data", Base64.getEncoder().encodeToString(Files.readAllBytes(file)));
            }
        }
        ((ObjectNode) message.path("message")).set("content", content);
        return message;
    }

    private void incoming(JsonNode value) throws Exception {
        // trace() journalled the message as it was read; it is durable before anything acts on it.
        flushRecords();
        boolean root = !value.hasNonNull("parent_tool_use_id");
        String type = value.path("type").asText();
        if (root && "conversation_reset".equals(type))
            throw new IllegalStateException("Claude changed conversation identity; start a new UCAI session for a new conversation.");
        if (root && (("system".equals(type) && "init".equals(value.path("subtype").asText())) || "result".equals(type)))
            store.confirmNativeId(sessionId, value.path("session_id").asText());
        if (root && "command_lifecycle".equals(type)
                && List.of("cancelled", "canceled", "failed", "discarded").contains(value.path("state").asText())) {
            turns.remove(value.path("command_uuid").asText());
            store.state(sessionId, turns.isEmpty() ? "idle" : "running");
            publishStatus("Connected");
        }
        if (root && "result".equals(type)) {
            String id = value.path("user_message_uuid").asText();
            boolean submittedTurn = turns.contains(id);
            for (JsonNode key : value.path("user_message_uuids")) submittedTurn |= turns.contains(key.asText());
            if (!submittedTurn) channelActive = false;
            boolean correlated = !id.isBlank();
            if (correlated) turns.remove(id);
            for (JsonNode key : value.path("user_message_uuids")) { turns.remove(key.asText()); correlated = true; }
            if (!correlated && turns.size() == 1) turns.clear();
            boolean error = value.path("is_error").asBoolean() || !"success".equals(value.path("subtype").asText());
            store.state(sessionId, turns.isEmpty() ? (error ? "failed" : "idle") : "running");
            publishStatus(error ? "Claude turn failed · see transcript" : TURN_COMPLETED);
        }
    }

    private CompletableFuture<JsonNode> request(final ClaudeCodeClient.Request request) throws Exception {
        // trace() journalled the request as it was read; it is durable before it is shown.
        flushRecords();
        requests.put(request.id(), request);
        request.cancellation().thenRun(new Runnable() {
            @Override public void run() {
                if (requests.remove(request.id(), request)) listener.resolved(obj().textNode(request.id()));
            }
        });
        if (request.isCancelled()) { requests.remove(request.id(), request); return null; }
        ObjectNode shown = obj().put("id", request.id()).put("method", "claude/" + request.payload().path("subtype").asText());
        shown.set("params", request.payload());
        publishStatus("Connected");
        listener.request(shown);
        return null;
    }

    @Override public CompletableFuture<Void> answer(final JsonNode id, final JsonNode response) {
        return submit(new Work() {
            @Override public void run() throws Exception {
                ClaudeCodeClient.Request request = requests.get(id.asText());
                if (request == null || request.isCancelled()) throw new IllegalStateException("This Claude request is no longer pending.");
                if (!response.isObject()) throw new IllegalArgumentException("Response must be an object.");
                if ("can_use_tool".equals(request.payload().path("subtype").asText())
                        && !List.of("allow", "deny").contains(response.path("behavior").asText()))
                    throw new IllegalArgumentException("Permission response must allow or deny.");
                // The answer is journalled by trace() as it is written to Claude.
                if (!request.respond(response)) throw new IllegalStateException("Claude cancelled the request before the answer was sent.");
                requests.remove(id.asText(), request);
                listener.resolved(id);
                publishStatus("Connected");
            }
        });
    }

    @Override public CompletableFuture<Void> interrupt() {
        synchronized (lifecycle) {
            if (closed || closing) return CompletableFuture.completedFuture(null);
            return interruption.interrupt(new SessionInterruption.Action() {
                @Override public void run() throws Exception {
                    listener.status("Stopping…", true);
                    interrupted = true;
                    // Journal the intent before Claude reacts to it: the turn's own result arrives
                    // first otherwise, and an interrupted turn reports error_during_execution.
                    if (lease != null) record("local", event("ucai/interrupted", obj()));
                    ClaudeCodeClient current = client;
                    boolean graceful = false;
                    if (current != null && current.isAlive() && !submitting.get() && nativePending.get() == 0
                            && !channelActive && !turns.isEmpty()) {
                        try {
                            current.interrupt(true).get(1500, TimeUnit.MILLISECONDS);
                            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
                            while (!turns.isEmpty() && current.isAlive() && System.nanoTime() < until) Thread.sleep(20);
                            graceful = current.isAlive() && turns.isEmpty();
                        } catch (Exception error) { log.debug("Native interrupt did not settle; stopping process", error); }
                    }
                    if (!graceful) {
                        // Startup, blocked submission, or missing interrupt acknowledgement: stop the owned tree.
                        if (current != null) current.close();
                        SessionMcpServer server = mcp;
                        if (server != null) server.stop();
                    }
                    turns.clear();
                    channelActive = false;
                    clearRequests();
                    if (lease != null) persistState(graceful ? "idle" : "disconnected");
                    if (graceful) interrupted = false;
                    listener.status(graceful ? "Interrupted" : "Interrupted · send or reconnect to resume", false);
                }
            });
        }
    }

    @Override public CompletableFuture<Void> models(final Consumer<JsonNode> result) {
        return submitNative(new Work() {
            @Override public void run() throws Exception {
                ensureConnected();
                checkInterrupted();
                result.accept(awaitNative(client.listModels(), 30000));
            }
        });
    }
    /**
     * set_model retunes a running conversation in place. Effort is a launch option with no control
     * request, so a changed effort relaunches Claude Code and resumes the stored native session.
     */
    @Override public CompletableFuture<Void> setModel(final String model, final String effort) {
        return submitNative(new Work() {
            @Override public void run() throws Exception {
                if (turnInProgress()) throw new IllegalStateException("Wait for Claude Code or interrupt the turn before changing the model.");
                if (lease == null) throw new IllegalStateException("This session does not own input.");
                reserveInput();
                ClaudeStore.Data current = store.load(sessionId);
                ClaudeConfig config = current.config();
                String chosen = model == null ? "" : model.trim();
                String reasoning = effort == null ? "" : effort.trim();
                boolean changed = !chosen.equals(config.model) || !reasoning.equals(config.effort);
                // set_model needs a name, and effort is a launch option, so only a named model
                // with unchanged effort can be retuned without relaunching.
                boolean inPlace = changed && !chosen.isEmpty() && reasoning.equals(config.effort);
                config.model = chosen;
                config.effort = reasoning;
                store.saveConfig(sessionId, current.revision(), config);
                data = store.load(sessionId);
                boolean live = client != null && client.isAlive();
                if (live && inPlace) {
                    awaitNative(client.setModel(chosen), 30000);
                    record("local", event("ucai/modelSettings", obj().put("model", chosen).put("effort", reasoning)));
                    flushRecords();
                    listener.loaded(data, true);
                    listener.status("Model set", false);
                } else if (live && changed) {
                    // Relaunching resumes the stored native session, so the conversation is kept.
                    listener.status("Reconnecting Claude Code to apply the change…", true);
                    stopProcess();
                    ensureConnected();
                    listener.status("Model and effort set", false);
                } else {
                    listener.loaded(data, true);
                    listener.status(changed ? "Model set · applied on the next connection" : "Model unchanged", false);
                }
            }
        });
    }

    /** Turn activity alone; unlike isActive() this ignores the control work running here. */
    private boolean turnInProgress() {
        return channelActive || submitting.get() || !turns.isEmpty() || interruption.isStopping();
    }

    @Override public CompletableFuture<Void> saveConfig(final SessionConfig value, final long revision) {
        return submit(new Work() {
            @Override public void run() throws Exception {
                if (!(value instanceof ClaudeConfig config)) throw new IllegalArgumentException("Expected Claude settings.");
                if (isActive()) throw new IllegalStateException("Wait for Claude Code or interrupt the turn before changing settings.");
                if (lease == null) throw new IllegalStateException("This session does not own input.");
                reserveInput();
                store.saveConfig(sessionId, revision, config);
                stopProcess();
                data = store.load(sessionId);
                listener.loaded(data, true);
                listener.status("Settings saved · applied on next send", false);
            }
        });
    }
    @Override public CompletableFuture<Void> saveDraft(JsonNode draft, final Consumer<Boolean> done) {
        final JsonNode snapshot = draft == null ? null : draft.deepCopy();
        CompletableFuture<Void> future = submit(new Work() {
            @Override public void run() throws Exception {
                if (lease == null) throw new IllegalStateException("This session does not own input.");
                reserveInput();
                store.saveDraft(sessionId, snapshot);
            }
        });
        if (done != null) future.whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void value, Throwable error) { done.accept(error == null); }
        });
        return future;
    }

    @Override public void close(JsonNode draft, final Consumer<Boolean> done) {
        CompletableFuture<Boolean> completion;
        synchronized (lifecycle) {
            if (closed) completion = CompletableFuture.completedFuture(true);
            else if (closing) completion = closeResult;
            else {
                final JsonNode snapshot = draft == null ? null : draft.deepCopy();
                final CompletableFuture<Boolean> result = new CompletableFuture<>();
                closeResult = result;
                completion = result;
                closing = true;
                control.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            interruption.settled().get(20, TimeUnit.SECONDS);
                            if (client != null && client.isAlive() && !turns.isEmpty()) {
                                try { client.interrupt(true).get(3, TimeUnit.SECONDS); }
                                catch (Exception error) { log.debug("Interrupt during Claude close failed", error); }
                            }
                            stopProcess();
                            if (ownedInput || !journal.isEmpty()) {
                                reserveInput();
                                if (snapshot != null) store.saveDraft(sessionId, snapshot);
                                flushRecords();
                                store.state(sessionId, "disconnected");
                                lease.close();
                                lease = null;
                            }
                            synchronized (lifecycle) {
                                closed = true; closing = false;
                                writer.shutdown(); control.shutdown(); interruption.close();
                            }
                            result.complete(true);
                        } catch (Exception error) {
                            synchronized (lifecycle) { closing = false; }
                            try { report("Could not save the session before closing: " + message(error)); }
                            finally { result.complete(false); }
                        }
                    }
                });
            }
        }
        if (done != null) completion.thenAccept(done);
    }
    private void stopProcess() throws Exception {
        channelActive = false;
        ClaudeCodeClient previous = client;
        client = null;
        if (previous != null) {
            previous.close();
            try { previous.termination().get(30, TimeUnit.SECONDS); }
            catch (Exception error) {
                client = previous; // Retain ownership until event delivery/shutdown is actually finished.
                throw error;
            }
        }
        if (mcp != null) { mcp.stop(); mcp = null; }
        turns.clear();
        clearRequests();
    }
    private void clearRequests() {
        for (String id : requests.keySet()) listener.resolved(obj().textNode(id));
        requests.clear();
    }
    /**
     * Each message written to or read from Claude is journalled once, as itself: "out" or "in".
     * Neither the pipe text it was parsed from nor the receipt that a write was flushed is kept
     * beside it; a failed write still reports stdin_failed. What is not a message stays a
     * ucai/raw note: launch, exit, stderr, failures and any frame that is not a JSON message.
     */
    private void trace(JsonNode observation) {
        String kind = observation.path("kind").asText();
        if ("stdin_written".equals(kind)) return;
        JsonNode message = "stdin".equals(kind) || "stdout".equals(kind) ? pipeMessage(observation) : null;
        if (message == null) record("local", event("ucai/raw", observation));
        else record("stdin".equals(kind) ? "out" : "in", message);
    }
    /** The JSON message a pipe observation carries, or null for a partial, blank or non-message frame. */
    private static JsonNode pipeMessage(JsonNode observation) {
        if (observation.path("partial").asBoolean() || !observation.path("text").isTextual()) return null;
        try {
            JsonNode value = JSON.readTree(observation.path("text").asText());
            return value instanceof ObjectNode && value.path("type").isTextual() ? value : null;
        } catch (Exception notJson) { return null; }
    }
    private void record(String direction, JsonNode payload) {
        journal.add(new ClaudeStore.Write(direction, payload.deepCopy()));
        scheduleDrain();
    }
    private void scheduleDrain() {
        if (persistenceFailed || writer.isShutdown() || !drainQueued.compareAndSet(false, true)) return;
        writer.execute(new Runnable() {
            @Override public void run() {
                try { drain(); }
                catch (Exception error) { storageFailure(error); }
                finally {
                    drainQueued.set(false);
                    if (!journal.isEmpty()) scheduleDrain();
                }
            }
        });
    }
    private void drain() throws Exception {
        while (!journal.isEmpty()) {
            if (lease == null || !lease.isValid(5)) throw new IllegalStateException("The PostgreSQL session lock was lost.");
            List<ClaudeStore.Write> batch = new ArrayList<>();
            for (ClaudeStore.Write entry : journal) { batch.add(entry); if (batch.size() == 100) break; }
            store.appendBatch(sessionId, batch);
            for (int i = 0; i < batch.size(); i++) journal.remove();
        }
        persistenceFailed = false;
    }
    private void flushRecords() throws Exception {
        awaitNative(writer.submit(new java.util.concurrent.Callable<Void>() {
            @Override public Void call() throws Exception { drain(); return null; }
        }), 60000);
    }
    private void persistState(final String state) {
        if (writer.isShutdown()) return;
        writer.execute(new Runnable() {
            @Override public void run() {
                try { store.state(sessionId, state); }
                catch (Exception error) { storageFailure(error); }
            }
        });
    }
    private void storageFailure(Exception error) {
        if (persistenceFailed) return;
        persistenceFailed = true;
        ClaudeCodeClient current = client;
        if (current != null) current.close();
        turns.clear();
        channelActive = false;
        report("PostgreSQL could not save Claude events. Claude was stopped; retry closing to save pending events. " + message(error));
    }
    private interface Work { void run() throws Exception; }
    private void checkInterrupted() {
        Long stamp = nativeGeneration.get();
        if (stamp != null) interruption.check(stamp);
    }
    private <T> T awaitNative(java.util.concurrent.Future<T> future, long timeoutMillis) throws Exception {
        Long stamp = nativeGeneration.get();
        return stamp == null ? future.get(timeoutMillis, TimeUnit.MILLISECONDS)
                : interruption.await(future, stamp, timeoutMillis);
    }
    private CompletableFuture<Void> submitNative(final Work work) {
        synchronized (lifecycle) {
            if (interruption.isStopping())
                return CompletableFuture.failedFuture(new CancellationException("Stop is still in progress"));
            final long stamp = interruption.generation();
            nativePending.incrementAndGet();
            return submit(new Work() {
                @Override public void run() throws Exception {
                    nativeGeneration.set(stamp);
                    try {
                        interruption.check(stamp);
                        work.run();
                        interruption.check(stamp);
                    } catch (Exception error) {
                        interruption.check(stamp);
                        throw error;
                    } finally { nativeGeneration.remove(); }
                }
            }).whenComplete(new BiConsumer<Void, Throwable>() {
                @Override public void accept(Void value, Throwable error) { nativePending.decrementAndGet(); }
            });
        }
    }
    private CompletableFuture<Void> submit(final Work work) {
        final CompletableFuture<Void> result = new CompletableFuture<>();
        synchronized (lifecycle) {
            if (closed || closing) return CompletableFuture.failedFuture(new IllegalStateException("Session is closing or closed."));
            control.execute(new Runnable() {
                @Override public void run() {
                    try { work.run(); result.complete(null); }
                    catch (Exception error) {
                        if (error instanceof CancellationException) {
                            try { listener.status("Interrupted · send or reconnect to resume", false); }
                            finally { result.completeExceptionally(error); }
                            return;
                        }
                        try {
                            if (lease != null) record("local", event("ucai/error", obj().put("message", message(error))));
                            report(message(error));
                            listener.status("Error · " + message(error), isActive());
                        } finally { result.completeExceptionally(error); }
                    }
                }
            });
        }
        return result;
    }
    /** Serialize competing send/result/exit status callbacks; inspect live state at publication time. */
    private void publishStatus(String idle) {
        synchronized (lifecycle) {
            boolean alive = client != null && client.isAlive();
            boolean active = alive && (channelActive || !turns.isEmpty());
            String status = !alive ? "Disconnected · reconnect to resume" : !requests.isEmpty()
                    ? "Waiting for your response" : active ? "Claude Code is working" : idle;
            listener.status(status, active);
        }
    }

    private void report(String text) { log.warn("Claude session {}: {}", sessionId, text); listener.failure(text); }
    private static String message(Throwable error) {
        while (error.getCause() != null && error.getCause() != error) error = error.getCause();
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
    private static ObjectNode obj() { return ClaudeCodeClient.object(); }
    private static ObjectNode event(String method, JsonNode params) { return obj().put("method", method).set("params", params); }
    public static ObjectNode emptyDraft() { ObjectNode value = obj().put("text", ""); value.putArray("files"); return value; }
}
