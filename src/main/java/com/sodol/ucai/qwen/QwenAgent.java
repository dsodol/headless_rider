package com.sodol.ucai.qwen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.dscw.mcp.generic.McpContext;
import com.sodol.dscw.mcp.tools.ToolResult;
import com.sodol.dscw.mcp.tools.ToolSchema;
import com.sodol.ucai.session.SessionAgent;
import com.sodol.ucai.session.SessionConfig;
import com.sodol.ucai.session.SessionDirectory;
import com.sodol.ucai.session.SessionMcpServer;
import com.sodol.ucai.session.TranscriptMeta;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Qwen chat agent shared by the UI and HTTP API. The API is stateless: UCAI's saved
 * messages are the conversation, and UCAI runs the tool loop with its own HR tools.
 * A tool call is saved before it runs and is never run again; user input is never resent.
 */
public final class QwenAgent implements SessionAgent {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_TOOL_RESULT_CHARS = 200_000;
    private static final String UNKNOWN_OUTCOME = "The outcome of this tool call is unknown: UCAI stopped while it may have been running."
            + " It was not run again. Check the current state before relying on it.";
    private final QwenStore store;
    private final UUID sessionId;
    private final Listener listener;
    private final QwenSettings settings;
    private final ExecutorService control = executor("ucai-qwen-control");
    private final ExecutorService turns = executor("ucai-qwen-turn");
    private final ExecutorService interrupts = executor("ucai-qwen-interrupt");
    private final ExecutorService writer = executor("ucai-qwen-events");
    private final ConcurrentLinkedQueue<QwenStore.Write> journal = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean drainQueued = new AtomicBoolean();
    private final AtomicBoolean submitting = new AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicLong stopGeneration = new java.util.concurrent.atomic.AtomicLong();
    /** Prompt tokens reported for the latest reply of the running turn. Turn thread only. */
    private long promptTokens;
    private final Map<String, Approval> requests = new ConcurrentHashMap<>();
    private final Set<String> approvedTools = ConcurrentHashMap.newKeySet();
    /** Model-visible conversation; mutated by the turn thread while a turn runs, otherwise by control. */
    private final List<ObjectNode> messages = new ArrayList<>();
    /** Tool calls of the current round that already have a saved result. Turn thread only. */
    private final Set<String> answered = new HashSet<>();
    private final Set<String> started = new HashSet<>();
    private final Object lifecycle = new Object();
    private volatile QwenStore.Data data;
    private volatile Connection lease;
    private volatile boolean closed, closing, persistenceFailed;
    private volatile boolean turnActive, stopRequested;
    private volatile QwenClient call;
    private volatile CompletableFuture<Void> turnDone = CompletableFuture.completedFuture(null);
    private CompletableFuture<Boolean> closeResult;
    private McpContext tools;
    private ArrayNode toolDefinitions;
    private boolean ownedInput;

    private record Approval(ObjectNode request, CompletableFuture<JsonNode> answer) { }

    public QwenAgent(QwenStore store, UUID id, Listener listener, QwenSettings settings) {
        this.store = store;
        sessionId = id;
        this.listener = listener;
        this.settings = settings == null ? new QwenSettings() : settings;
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
    @Override public boolean isActive() { return turnActive || submitting.get(); }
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
            rebuildHistory();
            listener.loaded(data, true);
            listener.status("Ready · Qwen replies when you send", false);
        } catch (Exception error) {
            listener.loaded(data, false);
            throw error;
        }
    }

    private void reserveInput() throws Exception {
        if (lease != null && !lease.isClosed() && lease.isValid(5)) return;
        if (lease != null) {
            // Do not keep a turn running after losing exclusive ownership.
            stopTurn();
            try { lease.close(); } catch (Exception error) { log.debug("Closing expired Qwen input lease", error); }
            lease = null;
        }
        lease = store.acquire(sessionId);
        ownedInput = true;
    }

    /**
     * Rebuilds the model-visible conversation from saved events. Each tool result is placed
     * directly after the assistant message that requested it. A call with no saved result was
     * interrupted by a crash; it receives a saved "unknown outcome" result and is not run again.
     */
    private void rebuildHistory() throws Exception {
        List<QwenStore.Event> events = store.history(sessionId);
        Map<String, ObjectNode> results = new LinkedHashMap<>();
        for (QwenStore.Event event : events)
            if ("qwen/toolResult".equals(event.payload().path("method").asText()))
                results.put(event.payload().path("params").path("callId").asText(), (ObjectNode) event.payload().path("params").path("message"));
        List<ObjectNode> rebuilt = new ArrayList<>();
        for (QwenStore.Event event : events) {
            JsonNode params = event.payload().path("params");
            switch (event.payload().path("method").asText()) {
                case "ucai/submission" -> rebuilt.add((ObjectNode) params.path("message").deepCopy());
                case "qwen/message" -> {
                    ObjectNode assistant = (ObjectNode) params.path("message").deepCopy();
                    rebuilt.add(assistant);
                    for (JsonNode toolCall : assistant.path("tool_calls")) {
                        String callId = toolCall.path("id").asText();
                        ObjectNode result = results.get(callId);
                        if (result == null) {
                            result = toolMessage(callId, UNKNOWN_OUTCOME);
                            record("local", event("qwen/toolResult", obj().put("turn", params.path("turn").asText())
                                    .put("callId", callId).put("name", toolCall.path("function").path("name").asText())
                                    .put("success", false).put("uncertain", true).set("message", result)));
                            results.put(callId, result);
                        }
                        rebuilt.add(result.deepCopy());
                    }
                }
                default -> { /* Tool results are placed with their calls. */ }
            }
        }
        flushRecords();
        synchronized (messages) {
            messages.clear();
            messages.addAll(rebuilt);
        }
    }

    @Override public CompletableFuture<Void> connect() {
        return submit(new Work() {
            @Override public void run() throws Exception {
                if (data == null) load();
                reserveInput();
                prepare();
                listener.status("Ready · " + data.config().effectiveModel() + " at " + settings.effectiveBaseUrl(data.config().baseUrl), false);
            }
        });
    }

    /** Validates everything a request needs before any user input is recorded. */
    private String prepare() throws Exception {
        data = store.load(sessionId);
        if (data.session().archived()) throw new IllegalStateException("Restore this session before continuing it.");
        Path directory = SessionDirectory.require(data.session().workingDirectory());
        settings.effectiveBaseUrl(data.config().baseUrl);
        String key = settings.apiKey();
        if (tools == null && data.config().mcpEnabled) {
            McpContext context = new McpContext("ucai-qwen", "/ucai-qwen/" + sessionId, "ucai-qwen");
            SessionMcpServer.registerTools(context, directory.toString(), data.config(), listener);
            ArrayNode definitions = JSON.createArrayNode();
            for (ToolSchema schema : context.listTools()) {
                if ("permission_prompt".equals(schema.name())) continue; // Claude Code's approval bridge, not a model tool.
                ObjectNode function = definitions.addObject().put("type", "function").putObject("function")
                        .put("name", schema.name()).put("description", schema.description());
                function.set("parameters", schema.inputSchema() == null ? obj().put("type", "object") : schema.inputSchema());
            }
            tools = context;
            toolDefinitions = definitions;
        }
        return key;
    }

    @Override public CompletableFuture<Void> sendAsync(final String submissionId, final String text, final List<Path> files) {
        if (!submitting.compareAndSet(false, true))
            return CompletableFuture.failedFuture(new IllegalStateException("Another submission is in progress."));
        final List<Path> attachments = List.copyOf(files);
        // Stop pressed after Send but before the turn starts must still prevent the request.
        final long generation = stopGeneration.get();
        return submit(new Work() {
            @Override public void run() throws Exception {
                if (turnActive) throw new IllegalStateException("Qwen is still working. Wait for the reply or press Stop.");
                if (stopGeneration.get() != generation) throw new CancellationException("Stopped before sending");
                UUID.fromString(submissionId);
                if (data == null) load();
                reserveInput();
                final String key = prepare();
                final QwenConfig config = data.config();
                final String baseUrl = settings.effectiveBaseUrl(config.baseUrl);
                ObjectNode user = userMessage(text, attachments);
                ObjectNode submission = obj().put("id", submissionId).put("text", text == null ? "" : text);
                ArrayNode paths = submission.putArray("files");
                for (Path file : attachments) paths.add(file.toString());
                submission.set("message", user);
                if (stopGeneration.get() != generation) throw new CancellationException("Stopped before sending");
                // The submission is durable before any request can carry it.
                record("local", event("ucai/submission", submission));
                flushRecords();
                synchronized (messages) { messages.add(user); }
                store.saveDraft(sessionId, emptyDraft());
                boolean started = false;
                synchronized (lifecycle) {
                    if (stopGeneration.get() == generation) {
                        stopRequested = false;
                        turnActive = true;
                        turnDone = CompletableFuture.runAsync(new Runnable() {
                            @Override public void run() { turn(submissionId, config, baseUrl, key); }
                        }, turns);
                        started = true;
                    }
                }
                listener.sent(submissionId);
                if (started) {
                    store.state(sessionId, "running");
                    listener.status("Qwen is working", true);
                } else {
                    // Saved but never requested: it is part of the conversation the next request carries.
                    record("local", event("qwen/turnCompleted", obj().put("turn", submissionId).put("status", "interrupted").put("rounds", 0)));
                    flushRecords();
                    listener.status("Interrupted", false);
                }
            }
        }).whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void value, Throwable error) { submitting.set(false); }
        });
    }

    public static ObjectNode userMessage(String text, List<Path> files) throws Exception {
        String body = text == null ? "" : text;
        if (body.isBlank() && files.isEmpty()) throw new IllegalArgumentException("Enter text or attach a file.");
        List<String> notes = new ArrayList<>();
        ArrayNode images = JSON.createArrayNode();
        long total = 0;
        for (Path file : files) {
            if (!file.isAbsolute() || !Files.isRegularFile(file)) throw new IllegalArgumentException("Attachment not found: " + file);
            String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
            String media = name.endsWith(".png") ? "image/png" : name.matches(".*\\.jpe?g$") ? "image/jpeg"
                    : name.endsWith(".gif") ? "image/gif" : name.endsWith(".webp") ? "image/webp" : null;
            if (media == null) { notes.add("Attached file: " + file.normalize()); continue; }
            total += Files.size(file);
            if (total > 8 * 1024 * 1024) throw new IllegalArgumentException("Image attachments exceed 8 MiB.");
            images.addObject().put("type", "image_url").putObject("image_url")
                    .put("url", "data:" + media + ";base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(file)));
        }
        String combined = body;
        for (String note : notes) combined += (combined.isEmpty() ? "" : "\n") + note;
        ObjectNode message = obj().put("role", "user");
        if (images.isEmpty()) return message.put("content", combined);
        ArrayNode content = message.putArray("content");
        if (!combined.isEmpty()) content.addObject().put("type", "text").put("text", combined);
        content.addAll(images);
        return message;
    }

    /** Model rounds and tool calls for one submission. Runs on the turn thread. */
    private void turn(String turn, QwenConfig config, String baseUrl, String key) {
        String status = "completed";
        String error = null;
        int round = 0;
        long turnStart = System.nanoTime();
        promptTokens = 0;
        try {
            while (true) {
                round++;
                if (round > config.maxToolRounds) {
                    status = "limit";
                    error = "Stopped after " + config.maxToolRounds + " model rounds in one turn. Send a message to continue.";
                    break;
                }
                checkStop();
                ObjectNode assistant = request(turn, round, config, baseUrl, key);
                if (!assistant.has("tool_calls")) break;
                answered.clear();
                started.clear();
                try {
                    for (JsonNode toolCall : assistant.path("tool_calls")) runTool(turn, toolCall, config);
                } catch (Exception stopped) {
                    // Every requested call needs a result before the next request. A started call whose
                    // result was not saved has an unknown outcome; it is reported, never run again.
                    for (JsonNode toolCall : assistant.path("tool_calls")) {
                        String callId = toolCall.path("id").asText();
                        if (answered.contains(callId)) continue;
                        if (started.contains(callId)) saveToolResult(turn, toolCall, false, UNKNOWN_OUTCOME, true);
                        else saveToolResult(turn, toolCall, false, "Not run: the turn stopped before this call.", false);
                    }
                    throw stopped;
                }
            }
        } catch (CancellationException stopped) {
            status = "interrupted";
        } catch (Exception failure) {
            status = "failed";
            error = message(failure);
            log.warn("Qwen session {} turn {} failed: {}", sessionId, turn, error);
        }
        ObjectNode completed = obj().put("turn", turn).put("status", status).put("rounds", round);
        if (error != null) completed.put("error", error);
        record("local", event("qwen/turnCompleted", completed));
        try {
            flushRecords();
            store.state(sessionId, "failed".equals(status) ? "failed" : "idle");
        } catch (Exception storageError) { storageFailure(storageError); }
        clearRequests();
        turnActive = false;
        // Like Claude, a failed turn is reported in the transcript and status, not a dialog.
        String summary = " · took " + TranscriptMeta.duration((System.nanoTime() - turnStart) / 1_000_000)
                + TranscriptMeta.context(promptTokens, config.contextWindow).replace(" | ", " · ");
        listener.status(switch (status) {
            case "completed" -> "Turn completed";
            case "interrupted" -> "Interrupted";
            case "limit" -> "Stopped at the tool-round limit";
            default -> "Qwen turn failed · see transcript";
        } + summary, false);
    }

    /** One streaming request; saves the complete assistant message (partial on Stop). */
    private ObjectNode request(final String turn, final int round, QwenConfig config, String baseUrl, String key) throws Exception {
        ObjectNode body = config.requestOptions();
        ObjectNode requestSettings = obj().put("turn", turn).put("round", round);
        for (String field : List.of("model", "reasoning_effort", "enable_thinking", "thinking_budget"))
            if (body.has(field)) requestSettings.set(field, body.get(field));
        record("local", event("qwen/request", requestSettings));
        flushRecords();
        checkStop();
        ArrayNode list = body.putArray("messages");
        String system = config.systemMessage(data.session().workingDirectory());
        if (!system.isEmpty()) list.addObject().put("role", "system").put("content", system);
        synchronized (messages) { for (ObjectNode message : messages) list.add(message); }
        config.addTools(body, toolDefinitions);
        ObjectNode summary = body.deepCopy();
        // Messages are saved individually as their own events; the request trace records the count.
        summary.set("messages", obj().put("count", list.size()).put("note", "Messages are the saved submission, message and tool-result events."));
        if (summary.has("tools")) summary.set("tools", obj().put("count", summary.path("tools").size()));
        trace("http-request", turn, round, baseUrl + "/chat/completions\n" + summary.toPrettyString());
        final Accumulator reply = new Accumulator();
        QwenClient client = new QwenClient(baseUrl, key);
        call = client;
        if (stopRequested) client.cancel();
        listener.status("Waiting for Qwen", true);
        try {
            client.stream(body, new QwenClient.Listener() {
                private String phase = "";
                @Override public void opened(int status, String requestId) {
                    trace("http-response", turn, round, "HTTP " + status + (requestId.isEmpty() ? "" : " · request " + requestId));
                }
                @Override public void chunk(JsonNode chunk) {
                    record("in", event("qwen/chunk", obj().put("turn", turn).put("round", round).set("chunk", chunk)));
                    reply.add(chunk);
                    // Publish only phase changes: thinking, then the visible reply or a tool request.
                    String next = phase;
                    for (JsonNode choice : chunk.path("choices")) {
                        JsonNode delta = choice.path("delta");
                        if (!delta.path("reasoning_content").asText("").isEmpty()) next = "Qwen is thinking";
                        if (!delta.path("content").asText("").isEmpty()) next = "Qwen is responding";
                        if (delta.path("tool_calls").size() > 0) next = "Qwen is preparing a tool call";
                    }
                    if (!next.equals(phase)) { phase = next; listener.status(next, true); }
                }
                @Override public void other(String line) { trace("sse", turn, round, line); }
            });
        } catch (CancellationException stopped) {
            saveMessage(turn, round, reply, true, config);
            throw stopped;
        } finally { call = null; }
        if (reply.error != null) throw new IllegalStateException("Qwen stream error: " + reply.error);
        return saveMessage(turn, round, reply, false, config);
    }

    private ObjectNode saveMessage(String turn, int round, Accumulator reply, boolean interrupted, QwenConfig config) {
        ObjectNode assistant = reply.message(!interrupted);
        if (interrupted && assistant.path("content").asText().isEmpty() && reply.reasoning.isEmpty()) return assistant;
        ObjectNode params = obj().put("turn", turn).put("round", round).put("finishReason", interrupted ? "interrupted" : reply.finishReason)
                .put("reasoning", reply.reasoning.toString()).put("model", reply.model).put("responseId", reply.id)
                .put("contextWindow", config.contextWindow);
        params.set("message", assistant);
        if (reply.usage != null) {
            params.set("usage", reply.usage);
            promptTokens = reply.usage.path("prompt_tokens").asLong(promptTokens);
        }
        record("local", event("qwen/message", params));
        synchronized (messages) { messages.add(assistant); }
        return assistant;
    }

    private void runTool(String turn, JsonNode toolCall, QwenConfig config) throws Exception {
        String name = toolCall.path("function").path("name").asText();
        String arguments = toolCall.path("function").path("arguments").asText();
        checkStop();
        if (!config.autoApproveMcpTools && !approvedTools.contains(name)) {
            String decision = approve(turn, toolCall);
            if ("acceptForSession".equals(decision)) approvedTools.add(name);
            if ("decline".equals(decision)) {
                saveToolResult(turn, toolCall, false, "The user declined this tool call.", false);
                return;
            }
            if ("cancel".equals(decision)) {
                stopRequested = true;
                saveToolResult(turn, toolCall, false, "Not run: the user cancelled the turn.", false);
                throw new CancellationException("Stopped");
            }
        }
        // The intent is durable before the tool can act; an unknown outcome is never retried.
        started.add(toolCall.path("id").asText());
        record("local", event("qwen/toolStart", obj().put("turn", turn).put("callId", toolCall.path("id").asText())
                .put("name", name).put("arguments", arguments)));
        flushRecords();
        listener.status("Running " + name, true);
        ToolResult result;
        if (tools == null || !tools.getToolNames().contains(name) || "permission_prompt".equals(name)) {
            result = ToolResult.error("Unknown tool: " + name);
        } else {
            JsonNode parsed;
            try { parsed = arguments.isBlank() ? obj() : JSON.readTree(arguments); }
            catch (Exception invalid) { parsed = null; }
            if (parsed == null || !parsed.isObject()) result = ToolResult.error("Tool arguments must be a JSON object: " + arguments);
            else {
                try { result = tools.callTool(name, parsed); }
                catch (RuntimeException failure) { result = ToolResult.error("Tool failed: " + message(failure)); }
            }
        }
        saveToolResult(turn, toolCall, result.success(), result.text() == null ? "" : result.text(), false);
        listener.status("Qwen is working", true);
    }

    private void saveToolResult(String turn, JsonNode toolCall, boolean success, String text, boolean uncertain) {
        if (text.length() > MAX_TOOL_RESULT_CHARS)
            text = text.substring(0, MAX_TOOL_RESULT_CHARS) + "\n[UCAI truncated this tool result at " + MAX_TOOL_RESULT_CHARS + " characters.]";
        String callId = toolCall.path("id").asText();
        answered.add(callId);
        ObjectNode message = toolMessage(callId, text);
        record("local", event("qwen/toolResult", obj().put("turn", turn).put("callId", callId)
                .put("name", toolCall.path("function").path("name").asText()).put("success", success)
                .put("uncertain", uncertain).set("message", message)));
        synchronized (messages) { messages.add(message); }
    }

    private static ObjectNode toolMessage(String callId, String text) {
        return obj().put("role", "tool").put("tool_call_id", callId).put("content", text);
    }

    /** Blocks the turn thread until the user answers; Stop cancels the wait. */
    private String approve(String turn, JsonNode toolCall) throws Exception {
        String id = UUID.randomUUID().toString();
        ObjectNode params = obj().put("turn", turn).put("callId", toolCall.path("id").asText())
                .put("tool", toolCall.path("function").path("name").asText());
        String arguments = toolCall.path("function").path("arguments").asText();
        JsonNode parsed;
        try { parsed = JSON.readTree(arguments); } catch (Exception invalid) { parsed = null; }
        if (parsed != null && parsed.isObject()) params.set("arguments", parsed); else params.put("arguments", arguments);
        ObjectNode shown = obj().put("id", id).put("method", "qwen/tool_approval");
        shown.set("params", params);
        record("local", event("qwen/toolApproval", shown));
        flushRecords();
        CompletableFuture<JsonNode> answer = new CompletableFuture<>();
        requests.put(id, new Approval(shown, answer));
        if (stopRequested) answer.complete(obj().put("decision", "cancel"));
        listener.request(shown);
        listener.status("Waiting for your response", true);
        JsonNode response = answer.get();
        return response.path("decision").asText("cancel");
    }

    @Override public CompletableFuture<Void> answer(final JsonNode id, final JsonNode response) {
        return submit(new Work() {
            @Override public void run() throws Exception {
                Approval approval = requests.get(id.asText());
                if (approval == null || approval.answer().isDone()) throw new IllegalStateException("This Qwen request is no longer pending.");
                if (!response.isObject() || !List.of("accept", "acceptForSession", "decline", "cancel").contains(response.path("decision").asText()))
                    throw new IllegalArgumentException("Response must contain decision accept, acceptForSession, decline or cancel.");
                record("out", event("qwen/toolApprovalResponse", obj().put("id", id.asText()).set("response", response)));
                flushRecords();
                requests.remove(id.asText(), approval);
                approval.answer().complete(response.deepCopy());
                listener.resolved(id);
                if (turnActive) listener.status("Qwen is working", true);
            }
        });
    }

    @Override public CompletableFuture<Void> interrupt() {
        synchronized (lifecycle) {
            if (closed || closing || !turnActive && !submitting.get()) return CompletableFuture.completedFuture(null);
            stopGeneration.incrementAndGet();
            final CompletableFuture<Void> result = new CompletableFuture<>();
            interrupts.execute(new Runnable() {
                @Override public void run() {
                    try {
                        listener.status("Stopping…", true);
                        stopTurn();
                        result.complete(null);
                    } catch (Exception error) { result.completeExceptionally(error); }
                }
            });
            return result;
        }
    }

    /** Cancels the request and pending approvals; a running tool finishes and its result is saved. */
    private void stopTurn() throws Exception {
        stopRequested = true;
        QwenClient current = call;
        if (current != null) current.cancel();
        for (Approval approval : requests.values()) approval.answer().complete(obj().put("decision", "cancel"));
        turnDone.get(60, TimeUnit.SECONDS);
    }

    @Override public CompletableFuture<Void> models(final Consumer<JsonNode> result) {
        return submit(new Work() {
            @Override public void run() throws Exception {
                if (data == null) load();
                String key = prepare();
                result.accept(new QwenClient(settings.effectiveBaseUrl(data.config().baseUrl), key).get("/models"));
            }
        });
    }

    /** Model and reasoning_effort travel in every request body, so only the saved setting changes. */
    @Override public CompletableFuture<Void> setModel(final String model, final String effort) {
        return submit(new Work() {
            @Override public void run() throws Exception {
                if (isActive()) throw new IllegalStateException("Wait for Qwen or stop the turn before changing the model.");
                if (lease == null) throw new IllegalStateException("This session does not own input.");
                reserveInput();
                QwenStore.Data current = store.load(sessionId);
                QwenConfig config = current.config();
                config.model = model == null ? "" : model.trim();
                config.effort = effort == null ? "" : effort.trim();
                // The pair is exclusive; choosing an effort retires an explicit budget.
                if (!config.effort.isEmpty()) config.thinkingBudget = 0;
                store.saveConfig(sessionId, current.revision(), config);
                data = store.load(sessionId);
                listener.loaded(data, true);
                listener.status("Model set · applied on the next send", false);
            }
        });
    }

    @Override public CompletableFuture<Void> saveConfig(final SessionConfig value, final long revision) {
        return submit(new Work() {
            @Override public void run() throws Exception {
                if (!(value instanceof QwenConfig config)) throw new IllegalArgumentException("Expected Qwen settings.");
                if (isActive()) throw new IllegalStateException("Wait for Qwen or stop the turn before changing settings.");
                if (lease == null) throw new IllegalStateException("This session does not own input.");
                reserveInput();
                store.saveConfig(sessionId, revision, config);
                tools = null;
                toolDefinitions = null;
                approvedTools.clear();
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
                            if (turnActive) stopTurn();
                            if (ownedInput || !journal.isEmpty()) {
                                reserveInput();
                                if (snapshot != null) store.saveDraft(sessionId, snapshot);
                                flushRecords();
                                store.state(sessionId, "idle");
                                lease.close();
                                lease = null;
                            }
                            synchronized (lifecycle) {
                                closed = true; closing = false;
                                writer.shutdown(); control.shutdown(); turns.shutdown(); interrupts.shutdown();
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

    private void clearRequests() {
        for (Map.Entry<String, Approval> entry : requests.entrySet()) {
            entry.getValue().answer().complete(obj().put("decision", "cancel"));
            listener.resolved(obj().textNode(entry.getKey()));
        }
        requests.clear();
    }

    private void checkStop() {
        if (stopRequested) throw new CancellationException("Stopped");
    }

    private void trace(String kind, String turn, int round, String text) {
        record("local", event("ucai/raw", obj().put("kind", kind).put("time", Instant.now().toString())
                .put("runId", turn).put("number", round).put("text", text)));
    }

    private void record(String direction, JsonNode payload) {
        journal.add(new QwenStore.Write(direction, payload.deepCopy()));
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
            List<QwenStore.Write> batch = new ArrayList<>();
            for (QwenStore.Write entry : journal) { batch.add(entry); if (batch.size() == 100) break; }
            store.appendBatch(sessionId, batch);
            for (int i = 0; i < batch.size(); i++) journal.remove();
        }
        persistenceFailed = false;
    }

    private void flushRecords() throws Exception {
        writer.submit(new java.util.concurrent.Callable<Void>() {
            @Override public Void call() throws Exception { drain(); return null; }
        }).get(60, TimeUnit.SECONDS);
    }

    private void storageFailure(Exception error) {
        if (persistenceFailed) return;
        persistenceFailed = true;
        stopRequested = true;
        QwenClient current = call;
        if (current != null) current.cancel();
        report("PostgreSQL could not save Qwen events. The turn was stopped; retry closing to save pending events. " + message(error));
    }

    private interface Work { void run() throws Exception; }

    private CompletableFuture<Void> submit(final Work work) {
        final CompletableFuture<Void> result = new CompletableFuture<>();
        synchronized (lifecycle) {
            if (closed || closing) return CompletableFuture.failedFuture(new IllegalStateException("Session is closing or closed."));
            control.execute(new Runnable() {
                @Override public void run() {
                    try { work.run(); result.complete(null); }
                    catch (CancellationException stopped) {
                        try { listener.status("Interrupted", false); }
                        finally { result.completeExceptionally(stopped); }
                    }
                    catch (Exception error) {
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

    private void report(String text) { log.warn("Qwen session {}: {}", sessionId, text); listener.failure(text); }
    private static String message(Throwable error) {
        while (error.getCause() != null && error.getCause() != error) error = error.getCause();
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
    private static ObjectNode obj() { return JSON.createObjectNode(); }
    private static ObjectNode event(String method, JsonNode params) { return obj().put("method", method).set("params", params); }
    public static ObjectNode emptyDraft() { ObjectNode value = obj().put("text", ""); value.putArray("files"); return value; }

    /** Combines streamed deltas into one assistant message. */
    private static final class Accumulator {
        final StringBuilder content = new StringBuilder();
        final StringBuilder reasoning = new StringBuilder();
        final Map<Integer, ObjectNode> calls = new LinkedHashMap<>();
        final Map<Integer, StringBuilder> arguments = new LinkedHashMap<>();
        String finishReason = "";
        String model = "";
        String id = "";
        JsonNode usage;
        String error;

        void add(JsonNode chunk) {
            if (chunk.has("error")) error = chunk.path("error").toString();
            if (chunk.hasNonNull("usage") && chunk.path("usage").isObject()) usage = chunk.path("usage");
            if (chunk.path("model").isTextual()) model = chunk.path("model").asText();
            if (chunk.path("id").isTextual()) id = chunk.path("id").asText();
            for (JsonNode choice : chunk.path("choices")) {
                JsonNode delta = choice.path("delta");
                if (delta.path("content").isTextual()) content.append(delta.path("content").asText());
                if (delta.path("reasoning_content").isTextual()) reasoning.append(delta.path("reasoning_content").asText());
                for (JsonNode part : delta.path("tool_calls")) {
                    int index = part.path("index").asInt(calls.size());
                    ObjectNode call = calls.get(index);
                    if (call == null) {
                        call = obj().put("id", "").put("type", "function");
                        call.putObject("function").put("name", "");
                        calls.put(index, call);
                        arguments.put(index, new StringBuilder());
                    }
                    if (part.path("id").isTextual() && !part.path("id").asText().isEmpty()) call.put("id", part.path("id").asText());
                    JsonNode function = part.path("function");
                    if (function.path("name").isTextual() && !function.path("name").asText().isEmpty())
                        ((ObjectNode) call.path("function")).put("name", function.path("name").asText());
                    if (function.path("arguments").isTextual()) arguments.get(index).append(function.path("arguments").asText());
                }
                if (choice.path("finish_reason").isTextual()) finishReason = choice.path("finish_reason").asText();
            }
        }

        /** Tool calls are kept only when the stream completed; a partial call is never run. */
        ObjectNode message(boolean complete) {
            ObjectNode message = obj().put("role", "assistant").put("content", content.toString());
            if (!complete || calls.isEmpty()) return message;
            ArrayNode list = message.putArray("tool_calls");
            for (Map.Entry<Integer, ObjectNode> entry : calls.entrySet()) {
                ObjectNode call = entry.getValue().deepCopy();
                if (call.path("id").asText().isEmpty()) call.put("id", "call_" + UUID.randomUUID().toString().replace("-", ""));
                ((ObjectNode) call.path("function")).put("arguments", arguments.get(entry.getKey()).toString());
                list.add(call);
            }
            return message;
        }
    }
}
