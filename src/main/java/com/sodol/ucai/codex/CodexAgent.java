package com.sodol.ucai.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.subapps.codex_ui.CodexAppServerClient;
import com.sodol.ucai.session.SessionAgent;
import com.sodol.ucai.session.SessionInterruption;
import java.util.concurrent.CancellationException;
import com.sodol.ucai.session.SessionMcpServer;
import com.sodol.ucai.session.SessionConfig;
import com.sodol.ucai.session.SessionData;
import com.sodol.ucai.session.SessionDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.BiConsumer;

/** One programmatic Codex agent. Control, event persistence and SWT callbacks are kept separate. */
public final class CodexAgent implements SessionAgent {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    /** Callbacks run off SWT; the frame dispatches them to its display. */
    public interface Listener extends SessionAgent.Listener {
        void loaded(CodexStore.Data data, boolean writable);
        @Override default void loaded(SessionData data, boolean writable) { loaded((CodexStore.Data) data, writable); }
        void status(String text, boolean active);
        void request(JsonNode request);
        void resolved(JsonNode requestId);
        void sent(String submissionId);
        void failure(String message);
    }

    private record Pending(String direction, JsonNode payload) { }
    private final CodexStore store;
    private final UUID sessionId;
    private final SessionAgent.Listener listener;
    private final List<String> commandOverride;
    private final com.sodol.ucai.session.AgentHomes homes;
    private final ExecutorService control = executor("ucai-codex-control");
    private final ExecutorService writer = executor("ucai-codex-events");
    private final ConcurrentLinkedQueue<Pending> journal = new ConcurrentLinkedQueue<>();
    private final Map<String, JsonNode> requests = new ConcurrentHashMap<>();
    private final AtomicBoolean submitting = new AtomicBoolean();
    private final AtomicBoolean drainQueued = new AtomicBoolean();
    private volatile CodexAppServerClient client;
    /** Last model/list seen, used to keep a pinned model from shipping an effort it rejects. */
    private volatile List<com.sodol.ucai.session.AgentModels.Choice> catalogue;
    private volatile CodexStore.Data data;
    private volatile String threadId;
    private volatile String turnId;
    private final Object lifecycle = new Object();
    private final SessionInterruption interruption = new SessionInterruption();
    private final ThreadLocal<Long> nativeGeneration = new ThreadLocal<>();
    private final java.util.concurrent.atomic.AtomicInteger nativePending = new java.util.concurrent.atomic.AtomicInteger();
    private final Object turnState = new Object();
    private CompletableFuture<Boolean> closeResult;
    private volatile boolean closing;
    private volatile boolean closed;
    private volatile boolean persistenceFailed;
    private volatile boolean active;
    private volatile SessionMcpServer mcp;
    private volatile boolean interrupted;
    private volatile Connection lease;
    private volatile boolean connected;
    private boolean ownedInput;
    private final AtomicBoolean awaitingNewThread = new AtomicBoolean();
    private final java.util.Set<String> completedTurns = ConcurrentHashMap.newKeySet();
    private final Map<String, JsonNode> activeItems = new ConcurrentHashMap<>();

    public CodexAgent(CodexStore store, UUID sessionId, SessionAgent.Listener listener) {
        this(store, sessionId, listener, null);
    }

    /** Explicit executable tokens, also used by local protocol fixtures. Null uses Codex on PATH. */
    public CodexAgent(CodexStore store, UUID sessionId, SessionAgent.Listener listener, List<String> commandOverride) {
        this(store, sessionId, listener, commandOverride, new com.sodol.ucai.session.AgentHomes());
    }

    public CodexAgent(CodexStore store, UUID sessionId, SessionAgent.Listener listener, List<String> commandOverride,
                      com.sodol.ucai.session.AgentHomes homes) {
        this.homes = homes;
        this.store = store;
        this.sessionId = sessionId;
        this.listener = listener;
        this.commandOverride = commandOverride == null ? null : List.copyOf(commandOverride);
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

    public boolean isClosed() { return closed; }
    public boolean isActive() { return active || submitting.get() || nativePending.get() > 0 || interruption.isStopping(); }
    public CodexStore.Data data() { return data; }
    public boolean hasPendingRequest(JsonNode id) { return requests.containsKey(id.toString()); }

    /** Opening a frame reads history and reserves its input; it does not launch Codex. */
    public CompletableFuture<Void> open() {
        return submit(new Work() {
            @Override public void run() throws Exception { load(); }
        });
    }

    private void load() throws Exception {
        data = store.load(sessionId);
        try {
            reserveInput();
            listener.loaded(data, true);
            listener.status(nativeGeneration.get() == null ? "Ready · Codex starts when you send" : "Preparing Codex…",
                    nativeGeneration.get() != null);
        } catch (Exception error) {
            listener.loaded(data, false);
            throw error;
        }
    }

    private void reserveInput() throws Exception {
        if (lease != null && !lease.isClosed() && lease.isValid(5)) return;
        if (lease != null) {
            // Native work must stop before another owner can drive the same conversation.
            stopProcess();
            try { lease.close(); } catch (Exception error) { log.debug("Closing expired Codex input lease", error); }
            lease = null;
        }
        lease = store.acquire(sessionId);
        ownedInput = true;
    }

    public CompletableFuture<Void> connect() {
        return submitNative(new Work() {
            @Override public void run() throws Exception { ensureConnected(); }
        });
    }

    private void ensureConnected() throws Exception {
        checkInterrupted();
        try { connectWorker(); }
        catch (Exception error) { stopProcess(); throw error; }
    }

    private void connectWorker() throws Exception {
        if (data == null) load();
        reserveInput();
        flushRecords();
        if (store.sessions().load(sessionId).effectiveArchived()) throw new IllegalStateException("Restore this session before continuing it.");
        if (connected && client != null && client.isAlive()) return;
        stopProcess();
        data = store.load(sessionId);
        if (data.session().effectiveArchived()) throw new IllegalStateException("Restore this session before continuing it.");
        Path cwd = SessionDirectory.require(data.session().workingDirectory());
        listener.status(data.threadId() == null ? "Starting Codex…" : "Resuming Codex…", true);
        CodexConfig config = data.config();
        config.validate();
        checkInterrupted();
        interrupted = false;
        if (config.mcpEnabled) {
            mcp = new SessionMcpServer(cwd.toString(), config, listener);
            mcp.start();
        }
        client = new CodexAppServerClient("ucai-" + sessionId, this::notification, this::fatal, this::serverRequest,
                new Consumer<JsonNode>() {
                    @Override public void accept(JsonNode observation) {
                        record("local", event("ucai/raw", observation));
                    }
                });
        List<String> command = commandOverride == null
                ? launchCommand(config, mcp == null ? null : mcp.url()) : commandOverride;
        synchronized (client) {
            checkInterrupted();
            if (!client.start(command, cwd, homes.environment(com.sodol.ucai.session.AgentType.CODEX, config.agentHome)))
                throw new IllegalStateException("Could not start Codex. Install the Codex CLI and sign in with codex login.");
        }
        checkInterrupted();
        rpc("initialize", initializeParams(), 20000);
        if (!client.notify("initialized", obj())) throw new IllegalStateException("Codex initialization failed.");
        requireAccount(config);
        ObjectNode params = threadParams(config, cwd);
        stripUnsupportedEffort(params, config);
        String nativeId = data.threadId();
        if (nativeId != null) params.put("threadId", nativeId);
        awaitingNewThread.set(nativeId == null);
        JsonNode result = rpc(nativeId == null ? "thread/start" : "thread/resume", params, 60000);
        awaitingNewThread.set(false);
        JsonNode thread = result.path("thread");
        threadId = thread.path("id").asText();
        store.saveThread(sessionId, thread);
        record("local", event("ucai/thread", thread));
        flushRecords();
        data = store.load(sessionId);
        // Reader notifications may already be newer than the resume snapshot.
        synchronized (turnState) {
            if (turnId == null) {
                for (JsonNode turn : thread.path("turns")) {
                    String id = turn.path("id").asText();
                    if ("inProgress".equals(turn.path("status").asText()) && !completedTurns.contains(id)) turnId = id;
                }
            }
            active = turnId != null;
            connected = true;
            persistState(active ? "running" : "idle");
            listener.status(active ? "Codex is working" : "Connected", active);
        }
        listener.loaded(data, true);
    }

    /**
     * account/read reports whether the selected CODEX_HOME holds credentials. Checking before the
     * first turn turns a home without them into a message naming the directory, instead of letting
     * every turn come back as a bare 401 from the responses endpoint. Credentials that exist but
     * are refused are a different fault (a stale or re-entitled account), so they are left to fail
     * on their own rather than being reported as a missing login.
     */
    private void requireAccount(CodexConfig config) throws Exception {
        JsonNode account;
        try { account = rpc("account/read", obj(), 20000); }
        catch (CodexAppServerClient.RpcException error) {
            // Only "no such method" is expected, from a server predating account/read. Any other
            // failure is reported: a swallowed one would resurface later as the bare 401 this check
            // exists to replace.
            if (error.error == null || error.error.path("code").asInt() != -32601) throw error;
            log.debug("Codex session {}: this app-server has no account/read", sessionId);
            return;
        }
        if (!account.path("account").isNull() && !account.path("account").isMissingNode()) return;
        // Only a server that says it needs a sign-in can prove one is missing.
        if (!account.path("requiresOpenaiAuth").asBoolean(false)) return;
        Path home = homes.effective(com.sodol.ucai.session.AgentType.CODEX, config.agentHome);
        throw new IllegalStateException("Codex has no credentials in " + home
                + ". Sign in with CODEX_HOME set to that directory, or choose a Codex home that is"
                + " already signed in under Options > UCAI > Agent home directories.");
    }

    /** The thread config carries the same effort, so it needs the same pair guard as applyModel. */
    private void stripUnsupportedEffort(ObjectNode params, CodexConfig config) {
        var known = catalogue;
        if (known == null || config.effort.isEmpty()) return;
        if (config.model.isBlank() || "default".equalsIgnoreCase(config.model)) return;
        if (com.sodol.ucai.session.AgentModels.supports(known, config.model, config.effort)) return;
        JsonNode overrides = params.path("config");
        if (overrides.isObject()) ((ObjectNode) overrides).remove("model_reasoning_effort");
    }

    /** Same process-level shell restrictions and own-server MCP approval as HR's Codex UI. */
    public static List<String> launchCommand(CodexConfig config, String mcpUrl) {
        List<String> command = new java.util.ArrayList<>(List.of("cmd.exe", "/d", "/c", "codex", "app-server"));
        if (config.disableShellTools) {
            command.add("-c");
            command.add("features.shell_tool=false");
            command.add("-c");
            command.add("features.unified_exec=false");
        }
        if (config.mcpEnabled && mcpUrl != null) {
            command.add("-c");
            command.add("mcp_servers.ucai.url=" + mcpUrl);
            if (config.autoApproveMcpTools) {
                command.add("-c");
                command.add("mcp_servers.ucai.default_tools_approval_mode=approve");
            }
        }
        return command;
    }

    public static ObjectNode threadParams(CodexConfig config, Path cwd) {
        ObjectNode params = obj().put("cwd", cwd.toString()).put("sandbox", config.sandbox)
                .put("approvalPolicy", config.approvalPolicy);
        if (!config.model.isBlank() && !"default".equalsIgnoreCase(config.model)) params.put("model", config.model);
        if ("replace".equals(config.systemPromptMode) && !config.systemPrompt.isEmpty()) params.put("baseInstructions", config.systemPrompt);
        String instructions = "append".equals(config.systemPromptMode) ? config.systemPrompt : "";
        if (!config.instructions.isEmpty()) instructions += (instructions.isEmpty() ? "" : "\n\n") + config.instructions;
        if (!instructions.isEmpty()) params.put("developerInstructions", instructions);
        ObjectNode overrides = config.nativeOverrides();
        if (!overrides.isEmpty()) params.set("config", overrides);
        return params;
    }

    public boolean send(final String submissionId, final String text, final List<Path> files) {
        return startSend(submissionId, text, files) != null;
    }

    /** Completion means native acknowledgement, not completion of the agent turn. */
    public CompletableFuture<Void> sendAsync(String submissionId, String text, List<Path> files) {
        CompletableFuture<Void> result = startSend(submissionId, text, files);
        return result != null ? result : CompletableFuture.failedFuture(
                new IllegalStateException("Another submission or close is in progress."));
    }

    private CompletableFuture<Void> startSend(final String submissionId, final String text, final List<Path> files) {
        if (closed || closing || !submitting.compareAndSet(false, true)) return null;
        CompletableFuture<Void> result = submitNative(new Work() {
            @Override public void run() throws Exception {
                boolean recordedSubmission = false;
                try {
                    ArrayNode input = input(text, files);
                    ensureConnected();
                    ObjectNode submission = obj().put("id", submissionId);
                    submission.set("input", input);
                    record("local", event("ucai/submission", submission));
                    recordedSubmission = true;
                    flushRecords(); // durable before native submission; never auto-retry an ambiguous send
                    ObjectNode params = obj().put("threadId", threadId);
                    params.set("input", input);
                    String activeTurn = turnId;
                    if (activeTurn != null) params.put("expectedTurnId", activeTurn);
                    else applyModel(params);
                    JsonNode response = rpc(activeTurn == null ? "turn/start" : "turn/steer", params, 60000);
                    synchronized (turnState) {
                        if (activeTurn == null) {
                            String started = response.path("turn").path("id").asText(null);
                            if (started != null && !completedTurns.contains(started)
                                    && "inProgress".equals(response.path("turn").path("status").asText())) {
                                turnId = started;
                                active = true;
                            }
                        }
                    }
                    store.saveDraft(sessionId, emptyDraft());
                } catch (Exception error) {
                    if (recordedSubmission) {
                        ObjectNode failure = obj().put("id", submissionId).put("message", message(error));
                        record("local", event("ucai/submissionFailed", failure));
                    }
                    stopProcess();
                    throw error;
                }
            }
        });
        // Completion releases admission exactly once, including if close won before enqueue.
        return result.whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void value, Throwable error) {
                submitting.set(false);
                if (error == null) {
                    listener.sent(submissionId);
                    listener.status(active ? "Codex is working" : "Connected", active);
                }
            }
        });
    }

    /**
     * turn/start overrides the model and effort for this turn and subsequent turns, so a change
     * takes effect without restarting Codex. Steering an active turn must not swap models.
     *
     * <p>Efforts are per-model, so a pinned model shipped with an inherited effort can be a pair
     * the model never accepted ("'none' is not supported with the 'gpt-6-astra' model"). When the
     * catalogue positively rules the pair out, the effort is dropped and the model's own default
     * applies instead of failing the turn.</p>
     */
    private void applyModel(ObjectNode params) {
        CodexConfig config = data.config();
        boolean pinned = !config.model.isBlank() && !"default".equalsIgnoreCase(config.model);
        if (pinned) params.put("model", config.model);
        if (config.effort.isEmpty()) return;
        var known = catalogue;
        if (pinned && known != null
                && !com.sodol.ucai.session.AgentModels.supports(known, config.model, config.effort)) {
            log.debug("Codex session {}: {} does not support effort {}; using the model default",
                    sessionId, config.model, config.effort);
            return;
        }
        params.put("effort", config.effort);
    }

    @Override public CompletableFuture<Void> setModel(final String model, final String effort) {
        return submit(new Work() {
            @Override public void run() throws Exception {
                if (active) throw new IllegalStateException("Wait for Codex or interrupt the turn before changing the model.");
                if (lease == null) throw new IllegalStateException("This session is open for input elsewhere.");
                reserveInput();
                CodexStore.Data current = store.load(sessionId);
                CodexConfig config = current.config();
                config.model = model == null ? "" : model.trim();
                config.effort = effort == null ? "" : effort.trim();
                store.saveConfig(sessionId, current.revision(), config);
                data = store.load(sessionId);
                listener.loaded(data, true);
                listener.status("Model set · applied on the next send", false);
            }
        });
    }

    public static ArrayNode input(String text, List<Path> files) throws Exception {
        ArrayNode input = CodexAppServerClient.textInput(text);
        for (Path file : files) {
            Path path = file.toAbsolutePath().normalize();
            if (!Files.isRegularFile(path)) throw new IllegalArgumentException("Attachment not found: " + path);
            String name = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
            if (name.matches(".*\\.(png|jpe?g|webp|gif)$"))
                input.addObject().put("type", "localImage").put("path", path.toString());
            else input.addObject().put("type", "text").put("text", "Attached file: " + path);
        }
        return input;
    }

    @Override public CompletableFuture<Void> interrupt() {
        synchronized (lifecycle) {
            if (closed || closing) return CompletableFuture.completedFuture(null);
            return interruption.interrupt(new SessionInterruption.Action() {
                @Override public void run() throws Exception {
                    listener.status("Stopping…", true);
                    interrupted = true;
                    CodexAppServerClient current = client;
                    boolean graceful = false;
                    if (current != null && current.isAlive() && !submitting.get() && nativePending.get() == 0
                            && turnId != null) {
                        try {
                            ObjectNode params = obj().put("threadId", threadId).put("turnId", turnId);
                            record("out", event("turn/interrupt", params));
                            current.request("turn/interrupt", params, 1500).get(1500, TimeUnit.MILLISECONDS);
                            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
                            while (active && current.isAlive() && System.nanoTime() < until) Thread.sleep(20);
                            graceful = current.isAlive() && !active;
                        } catch (Exception error) { log.debug("Native interrupt did not settle; stopping process", error); }
                    }
                    if (!graceful) {
                        // Startup, blocked submission, or missing interrupt acknowledgement: stop the owned tree.
                        if (current != null) current.close();
                        SessionMcpServer server = mcp;
                        if (server != null) server.stop();
                    }
                    synchronized (turnState) { active = false; connected = graceful; turnId = null; }
                    clearRequests();
                    if (lease != null) {
                        record("local", event("ucai/interrupted", obj()));
                        persistState(graceful ? "idle" : "disconnected");
                    }
                    if (graceful) interrupted = false;
                    listener.status(graceful ? "Interrupted" : "Interrupted · send or reconnect to resume", false);
                }
            });
        }
    }

    public CompletableFuture<Void> answer(final JsonNode id, final JsonNode response) {
        return submit(new Work() {
            @Override public void run() throws Exception {
                if (!requests.containsKey(id.toString())) throw new IllegalStateException("This Codex request is no longer pending.");
                ObjectNode envelope = obj();
                envelope.set("id", id);
                envelope.set("result", response);
                record("out", envelope);
                flushRecords(); // approval is stored before work is allowed to continue
                if (client == null || !client.respond(id, response)) throw new IllegalStateException("Could not send the answer to Codex.");
                requests.remove(id.toString());
                listener.resolved(id);
                listener.status(active ? "Codex is working" : "Connected", active);
            }
        });
    }

    public CompletableFuture<Void> saveDraft(final JsonNode draft, final Consumer<Boolean> done) {
        final JsonNode snapshot = draft == null ? null : draft.deepCopy();
        CompletableFuture<Void> result = submit(new Work() {
            @Override public void run() throws Exception {
                if (lease == null) throw new IllegalStateException("This session does not own input.");
                reserveInput();
                store.saveDraft(sessionId, snapshot);
            }
        });
        if (done != null) result.whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void value, Throwable error) { done.accept(error == null); }
        });
        return result;
    }

    @Override public CompletableFuture<Void> saveConfig(SessionConfig config, long revision) {
        if (!(config instanceof CodexConfig codex))
            return CompletableFuture.failedFuture(new IllegalArgumentException("Expected Codex settings."));
        return saveConfig(codex, revision);
    }

    public CompletableFuture<Void> saveConfig(final CodexConfig config, final long revision) {
        return submit(new Work() {
            @Override public void run() throws Exception {
                if (active) throw new IllegalStateException("Wait for Codex or interrupt the turn before changing settings.");
                if (lease == null) throw new IllegalStateException("This session is open for input elsewhere.");
                reserveInput();
                store.saveConfig(sessionId, revision, config);
                stopProcess();
                data = store.load(sessionId);
                listener.loaded(data, true);
                listener.status("Settings saved · applied on next send", false);
            }
        });
    }

    /** Keeps the catalogue for the pair check below. */
    public CompletableFuture<Void> models(final Consumer<JsonNode> result) {
        return submitNative(new Work() {
            @Override public void run() throws Exception {
                ensureConnected();
                ObjectNode merged = listModels(CodexAgent.this::rpc);
                catalogue = com.sodol.ucai.session.AgentModels.parse(
                        com.sodol.ucai.session.AgentType.CODEX, merged);
                result.accept(merged);
            }
        });
    }

    /** One app-server request; a session journals its calls, a one-off model read does not. */
    public interface Rpc { JsonNode call(String method, ObjectNode params, long timeout) throws Exception; }

    /** Follows nextCursor so the catalogue is complete; the pages merge into one model/list response. */
    public static ObjectNode listModels(Rpc rpc) throws Exception {
        ObjectNode merged = obj();
        ArrayNode data = merged.putArray("data");
        String cursor = null;
        for (int page = 0; page < 20; page++) {
            ObjectNode params = obj().put("limit", 100).put("includeHidden", false);
            if (cursor != null) params.put("cursor", cursor);
            JsonNode response = rpc.call("model/list", params, 20000);
            for (JsonNode model : response.path("data")) data.add(model);
            cursor = response.path("nextCursor").asText(null);
            if (cursor == null || cursor.isEmpty()) break;
        }
        merged.putNull("nextCursor");
        return merged;
    }

    /** The initialize request a session sends, so a one-off model read looks the same to Codex. */
    public static ObjectNode initializeParams() {
        ObjectNode init = obj();
        init.putObject("clientInfo").put("name", "ucai").put("title", "UCAI").put("version", "1.0");
        init.putObject("capabilities").put("experimentalApi", true);
        return init;
    }

    /** Closing flushes events asynchronously. A null draft preserves the stored draft (e.g. while a frame is loading). */
    public void close(final JsonNode draft, final Consumer<Boolean> done) {
        CompletableFuture<Boolean> completion;
        synchronized (lifecycle) {
            if (closed) completion = CompletableFuture.completedFuture(true);
            else if (closing) completion = closeResult;
            else {
                final JsonNode snapshot = draft == null ? null : draft.deepCopy();
                final CompletableFuture<Boolean> result = new CompletableFuture<>();
                closing = true;
                closeResult = result;
                completion = result;
                control.execute(new Runnable() {
                    @Override public void run() { closeWorker(snapshot, result); }
                });
            }
        }
        if (done != null) completion.thenAccept(done);
    }

    private void closeWorker(JsonNode draft, CompletableFuture<Boolean> result) {
        try {
            interruption.settled().get(20, TimeUnit.SECONDS);
            if (client != null && client.isAlive() && turnId != null) {
                try { rpc("turn/interrupt", obj().put("threadId", threadId).put("turnId", turnId), 3000); }
                catch (Exception error) { log.debug("Interrupt during close failed", error); }
            }
            stopProcess();
            if (ownedInput || !journal.isEmpty()) {
                reserveInput();
                if (draft != null) store.saveDraft(sessionId, draft);
                flushRecords();
                store.state(sessionId, "disconnected");
                lease.close();
                lease = null;
            }
            synchronized (lifecycle) {
                closed = true;
                closing = false;
                writer.shutdown();
                control.shutdown();
                interruption.close();
            }
            result.complete(true);
        } catch (Exception error) {
            synchronized (lifecycle) { closing = false; }
            try { report("Could not save the session before closing: " + message(error)); }
            finally { result.complete(false); }
        }
    }

    private void notification(JsonNode message) {
        record("in", message);
        JsonNode params = message.path("params");
        String method = message.path("method").asText();
        if ("item/started".equals(method))
            activeItems.put(params.path("item").path("id").asText(), params.path("item").deepCopy());
        else if ("item/completed".equals(method))
            activeItems.remove(params.path("item").path("id").asText());
        String eventThread = params.path("threadId").asText();
        boolean mainThread = threadId == null || eventThread.isEmpty() || eventThread.equals(threadId);
        if ("thread/started".equals(method) && awaitingNewThread.compareAndSet(true, false)) {
            // Save the native id before the first turn, including if the thread/start response is lost.
            final JsonNode thread = params.path("thread").deepCopy();
            writer.submit(new Runnable() {
                @Override public void run() {
                    try { store.saveThread(sessionId, thread); }
                    catch (Exception error) { storageFailure(error); }
                }
            });
        } else if ("turn/started".equals(method) && mainThread) {
            synchronized (turnState) {
                String started = params.path("turn").path("id").asText();
                if (completedTurns.contains(started)) return;
                turnId = started;
                active = true;
                persistState("running");
                listener.status("Codex is working", true);
            }
        } else if ("turn/completed".equals(method) && mainThread) {
            synchronized (turnState) {
                String completed = params.path("turn").path("id").asText();
                completedTurns.add(completed);
                if (turnId != null && !turnId.equals(completed)) return;
                turnId = null;
                active = false;
                clearRequests();
                String status = params.path("turn").path("status").asText("completed");
                persistState("failed".equals(status) ? status : params.path("turn").path("status").asText("idle"));
                String reason = turnFailure(params.path("turn"));
                if (reason == null) listener.status("completed".equals(status) ? TURN_COMPLETED : "Turn " + status, false);
                else {
                    // Without this the turn reports only "Turn failed" and the cause stays in the
                    // child's stderr, where nothing reads it.
                    record("local", event("ucai/error", obj().put("message", reason)));
                    listener.status("Turn failed · " + reason, false);
                    listener.failure(reason);
                }
            }
        } else if ("serverRequest/resolved".equals(method)) {
            JsonNode id = params.path("requestId");
            requests.remove(id.toString());
            listener.resolved(id);
        }
    }

    /** The reason a failed turn carries in Turn.error, or null when the turn did not fail. */
    private static String turnFailure(JsonNode turn) {
        if (!"failed".equals(turn.path("status").asText())) return null;
        JsonNode error = turn.path("error");
        String message = error.path("message").asText("").trim();
        String details = error.path("additionalDetails").asText("").trim();
        if (message.isEmpty()) return details.isEmpty() ? "Codex reported no reason." : details;
        return details.isEmpty() || details.equals(message) ? message : message + " · " + details;
    }

    private void serverRequest(JsonNode request) {
        record("in", request);
        String method = request.path("method").asText();
        if (List.of("item/commandExecution/requestApproval", "item/fileChange/requestApproval",
                "item/permissions/requestApproval", "item/tool/requestUserInput", "tool/requestUserInput",
                "mcpServer/elicitation/request").contains(method)) {
            requests.put(request.path("id").toString(), request.deepCopy());
            listener.status("Waiting for your response", active);
            ObjectNode shown = (ObjectNode) request.deepCopy();
            JsonNode item = activeItems.get(request.path("params").path("itemId").asText());
            if (item != null) ((ObjectNode) shown.path("params")).set("actionDetails", item);
            listener.request(shown);
        } else {
            ObjectNode response = obj();
            response.set("id", request.path("id"));
            response.putObject("error").put("code", -32601).put("message", "Unsupported client request: " + method);
            record("out", response);
            CodexAppServerClient current = client;
            if (current != null) current.respondError(request.path("id"), -32601, "Unsupported client request: " + method);
            listener.failure("Codex requested an unsupported client operation: " + method);
        }
    }

    private void fatal(String reason) {
        if (closing || closed || client == null || interrupted || interruption.isStopping()) return;
        synchronized (turnState) {
            connected = false;
            active = false;
            turnId = null;
            clearRequests();
            persistState("disconnected");
        }
        record("local", event("ucai/error", obj().put("message", "Codex disconnected: " + reason)));
        listener.status("Disconnected · send or reconnect to resume", false);
    }

    private JsonNode rpc(String method, ObjectNode params, long timeout) throws Exception {
        record("out", event(method, params));
        flushRecords();
        checkInterrupted();
        JsonNode response = awaitNative(client.request(method, params, timeout), timeout + 1000);
        ObjectNode result = obj().put("requestMethod", method);
        result.set("result", response);
        record("local", event("ucai/response", result));
        return response;
    }

    private void persistState(final String state) {
        if (writer.isShutdown()) return;
        writer.submit(new Runnable() {
            @Override public void run() {
                try { store.state(sessionId, state); }
                catch (Exception error) { storageFailure(error); }
            }
        });
    }

    private void record(String direction, JsonNode payload) {
        journal.add(new Pending(direction, payload.deepCopy()));
        scheduleDrain();
    }

    private void scheduleDrain() {
        if (persistenceFailed || writer.isShutdown() || !drainQueued.compareAndSet(false, true)) return;
        writer.submit(new Runnable() {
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
            if (lease == null || !lease.isValid(5))
                throw new IllegalStateException("The PostgreSQL session lock was lost.");
            List<CodexStore.Write> batch = new java.util.ArrayList<>();
            for (Pending pending : journal) {
                batch.add(new CodexStore.Write(pending.direction(), pending.payload()));
                if (batch.size() == 100) break;
            }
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

    private void storageFailure(Exception error) {
        if (persistenceFailed) return;
        persistenceFailed = true;
        // Freeze native work when its durable history cannot be saved; the in-memory queue is retained.
        CodexAppServerClient current = client;
        if (current != null) current.close();
        active = false;
        report("PostgreSQL could not save Codex events. Codex was stopped; reopen the connection or retry closing to save pending events. "
                + message(error));
    }

    private void stopProcess() {
        CodexAppServerClient previous = client;
        client = null;
        if (previous != null) previous.close();
        if (mcp != null) { mcp.stop(); mcp = null; }
        synchronized (turnState) {
            turnId = null;
            active = false;
            connected = false;
        }
        awaitingNewThread.set(false);
        activeItems.clear();
        clearRequests();
    }

    private void clearRequests() {
        for (JsonNode request : requests.values()) listener.resolved(request.path("id"));
        requests.clear();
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
            if (closed || closing)
                return CompletableFuture.failedFuture(new IllegalStateException("Session is closing or closed."));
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
                            String text = message(error);
                            if (lease != null) record("local", event("ucai/error", obj().put("message", text)));
                            report(text);
                            listener.status("Error · " + text, active);
                        } catch (RuntimeException callbackError) {
                            log.error("Session error callback failed", callbackError);
                        } finally { result.completeExceptionally(error); }
                    }
                }
            });
        }
        return result;
    }

    private void report(String text) {
        log.warn("Codex session {}: {}", sessionId, text);
        listener.failure(text);
    }

    private static String message(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
    }

    private static ObjectNode obj() { return CodexAppServerClient.obj(); }
    private static ObjectNode event(String method, JsonNode params) {
        ObjectNode event = obj().put("method", method);
        event.set("params", params);
        return event;
    }
    public static ObjectNode emptyDraft() {
        ObjectNode draft = obj().put("text", "");
        draft.putArray("files");
        return draft;
    }
}
