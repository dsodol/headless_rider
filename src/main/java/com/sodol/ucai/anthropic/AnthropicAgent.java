package com.sodol.ucai.anthropic;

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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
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
 * Anthropic Messages API agent shared by the UI and HTTP API. The API is stateless: UCAI's saved
 * messages are the conversation, and UCAI runs the tool loop with its own HR tools. A tool call
 * is saved before it runs and is never run again; user input is never resent. Assistant content
 * is stored exactly as received, so thinking blocks go back signed and unmodified as the API requires.
 */
public final class AnthropicAgent implements SessionAgent {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_TOOL_RESULT_CHARS = 200_000;
    private static final String UNKNOWN_OUTCOME = "The outcome of this tool call is unknown: UCAI stopped while it may have been running."
            + " It was not run again. Check the current state before relying on it.";
    private final AnthropicStore store;
    private final UUID sessionId;
    private final Listener listener;
    private final AnthropicSettings settings;
    private final ExecutorService control = executor("ucai-anthropic-control");
    private final ExecutorService turns = executor("ucai-anthropic-turn");
    private final ExecutorService interrupts = executor("ucai-anthropic-interrupt");
    private final ExecutorService writer = executor("ucai-anthropic-events");
    private final ConcurrentLinkedQueue<AnthropicStore.Write> journal = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean drainQueued = new AtomicBoolean();
    private final AtomicBoolean submitting = new AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicLong stopGeneration = new java.util.concurrent.atomic.AtomicLong();
    /** Prompt tokens (input plus cache) reported for the latest reply of the running turn. Turn thread only. */
    private long promptTokens;
    private final Map<String, Approval> requests = new ConcurrentHashMap<>();
    private final Set<String> approvedTools = ConcurrentHashMap.newKeySet();
    /** Model-visible conversation; mutated by the turn thread while a turn runs, otherwise by control. */
    private final List<ObjectNode> messages = new ArrayList<>();
    /** Tool calls of the current round that already have a saved result, in call order. Turn thread only. */
    private final Map<String, ObjectNode> results = new LinkedHashMap<>();
    private final Set<String> started = new HashSet<>();
    /** Each model's own max_tokens limit by base URL and model, for maxTokens 0. Turn thread only. */
    private final Map<String, Integer> modelLimits = new HashMap<>();
    /** Limit lookups that failed in the running turn, so a failing endpoint is not asked every round. Turn thread only. */
    private final Set<String> failedLimitLookups = new HashSet<>();
    private final Object lifecycle = new Object();
    private volatile AnthropicStore.Data data;
    private volatile Connection lease;
    private volatile boolean closed, closing, persistenceFailed;
    private volatile boolean turnActive, stopRequested;
    private volatile AnthropicClient call;
    private volatile CompletableFuture<Void> turnDone = CompletableFuture.completedFuture(null);
    private CompletableFuture<Boolean> closeResult;
    private McpContext tools;
    private ArrayNode toolDefinitions;
    private boolean ownedInput;

    private record Approval(ObjectNode request, CompletableFuture<JsonNode> answer) { }
    /** One completed API round: the assistant message as received and why it stopped. */
    private record Reply(ObjectNode message, String stopReason) { }

    public AnthropicAgent(AnthropicStore store, UUID id, Listener listener, AnthropicSettings settings) {
        this.store = store;
        sessionId = id;
        this.listener = listener;
        this.settings = settings == null ? new AnthropicSettings() : settings;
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
            listener.status("Ready · Claude replies when you send", false);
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
            try { lease.close(); } catch (Exception error) { log.debug("Closing expired Anthropic input lease", error); }
            lease = null;
        }
        lease = store.acquire(sessionId);
        ownedInput = true;
    }

    /**
     * Rebuilds the model-visible conversation from saved events. Each assistant message is followed
     * by one user message holding the results of every tool it called, in call order, as the API
     * requires. A call with no saved result was interrupted by a crash; it receives a saved
     * "unknown outcome" result and is not run again.
     */
    private void rebuildHistory() throws Exception {
        List<JsonNode> payloads = new ArrayList<>();
        for (AnthropicStore.Event event : store.history(sessionId)) payloads.add(event.payload());
        List<ObjectNode> rebuilt = rebuild(payloads, new java.util.function.BiFunction<String, JsonNode, ObjectNode>() {
            @Override public ObjectNode apply(String turn, JsonNode call) {
                ObjectNode result = toolResultBlock(call.path("id").asText(), UNKNOWN_OUTCOME, true);
                record("local", event("anthropic/toolResult", obj().put("turn", turn)
                        .put("callId", call.path("id").asText()).put("name", call.path("name").asText())
                        .put("success", false).put("uncertain", true).set("block", result)));
                return result;
            }
        });
        flushRecords();
        synchronized (messages) {
            messages.clear();
            messages.addAll(rebuilt);
        }
    }

    /**
     * The model-visible messages for saved history events (submissions, messages, tool results).
     * missing supplies the result block for a call that has none saved, so the caller can journal it.
     */
    public static List<ObjectNode> rebuild(List<JsonNode> payloads, java.util.function.BiFunction<String, JsonNode, ObjectNode> missing) {
        Map<String, ObjectNode> saved = new LinkedHashMap<>();
        for (JsonNode payload : payloads)
            if ("anthropic/toolResult".equals(payload.path("method").asText()))
                saved.put(payload.path("params").path("callId").asText(), (ObjectNode) payload.path("params").path("block"));
        List<ObjectNode> rebuilt = new ArrayList<>();
        for (JsonNode payload : payloads) {
            JsonNode params = payload.path("params");
            switch (payload.path("method").asText()) {
                case "ucai/submission" -> rebuilt.add((ObjectNode) params.path("message").deepCopy());
                case "anthropic/message" -> {
                    ObjectNode assistant = modelVisible(params.path("message"), params.path("interrupted").asBoolean());
                    if (assistant == null) continue;
                    rebuilt.add(assistant);
                    ObjectNode user = obj().put("role", "user");
                    ArrayNode content = user.putArray("content");
                    for (JsonNode block : assistant.path("content")) {
                        if (!"tool_use".equals(block.path("type").asText())) continue;
                        String callId = block.path("id").asText();
                        ObjectNode result = saved.get(callId);
                        if (result == null) {
                            result = missing.apply(params.path("turn").asText(), block);
                            saved.put(callId, result);
                        }
                        content.add(result.deepCopy());
                    }
                    if (!content.isEmpty()) rebuilt.add(user);
                }
                default -> { /* Tool results are placed with their calls. */ }
            }
        }
        return rebuilt;
    }

    /**
     * What of a saved assistant message the API accepts back. A completed reply goes back whole:
     * thinking blocks keep their signature and the API filters old ones itself. A reply that was
     * stopped keeps only the finished text and signed thinking; an unsigned thinking block would be
     * rejected as modified and a partial tool call must never be run. Null when nothing remains.
     */
    public static ObjectNode modelVisible(JsonNode message, boolean interrupted) {
        if (!interrupted) return (ObjectNode) message.deepCopy();
        ObjectNode assistant = obj().put("role", "assistant");
        ArrayNode content = assistant.putArray("content");
        for (JsonNode block : message.path("content")) {
            switch (block.path("type").asText()) {
                case "text" -> { if (!block.path("text").asText().isEmpty()) content.add(block.deepCopy()); }
                case "thinking" -> { if (!block.path("signature").asText().isEmpty()) content.add(block.deepCopy()); }
                case "redacted_thinking" -> content.add(block.deepCopy());
                default -> { /* tool_use and anything partial stay out. */ }
            }
        }
        return content.isEmpty() ? null : assistant;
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
        if (data.session().effectiveArchived()) throw new IllegalStateException("Restore this session before continuing it.");
        Path directory = SessionDirectory.require(data.session().workingDirectory());
        settings.effectiveBaseUrl(data.config().baseUrl);
        String key = settings.apiKey();
        if (tools == null && data.config().mcpEnabled) {
            McpContext context = new McpContext("ucai-anthropic", "/ucai-anthropic/" + sessionId, "ucai-anthropic");
            SessionMcpServer.registerTools(context, directory.toString(), data.config(), listener);
            ArrayNode definitions = JSON.createArrayNode();
            for (ToolSchema schema : context.listTools()) {
                if ("permission_prompt".equals(schema.name())) continue; // Claude Code's approval bridge, not a model tool.
                ObjectNode tool = definitions.addObject().put("name", schema.name()).put("description", schema.description());
                tool.set("input_schema", schema.inputSchema() == null ? obj().put("type", "object") : schema.inputSchema());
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
                if (turnActive) throw new IllegalStateException("Claude is still working. Wait for the reply or press Stop.");
                if (stopGeneration.get() != generation) throw new CancellationException("Stopped before sending");
                UUID.fromString(submissionId);
                if (data == null) load();
                reserveInput();
                final String key = prepare();
                final AnthropicConfig config = data.config();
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
                    listener.status("Claude is working", true);
                } else {
                    // Saved but never requested: it is part of the conversation the next request carries.
                    record("local", event("anthropic/turnCompleted", obj().put("turn", submissionId).put("status", "interrupted").put("rounds", 0)));
                    flushRecords();
                    listener.status("Interrupted", false);
                }
            }
        }).whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void value, Throwable error) { submitting.set(false); }
        });
    }

    /** A user message as content blocks: the text, then each image attachment as base64. */
    public static ObjectNode userMessage(String text, List<Path> files) throws Exception {
        String body = text == null ? "" : text;
        if (body.isBlank() && files.isEmpty()) throw new IllegalArgumentException("Enter text or attach a file.");
        List<String> notes = new ArrayList<>();
        ArrayNode images = JSON.createArrayNode();
        for (Path file : files) {
            if (!file.isAbsolute() || !Files.isRegularFile(file)) throw new IllegalArgumentException("Attachment not found: " + file);
            String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
            String media = name.endsWith(".png") ? "image/png" : name.matches(".*\\.jpe?g$") ? "image/jpeg"
                    : name.endsWith(".gif") ? "image/gif" : name.endsWith(".webp") ? "image/webp" : null;
            if (media == null) { notes.add("Attached file: " + file.normalize()); continue; }
            if (Files.size(file) > 5 * 1024 * 1024) throw new IllegalArgumentException("The API accepts images up to 5 MB: " + file);
            images.addObject().put("type", "image").putObject("source").put("type", "base64").put("media_type", media)
                    .put("data", Base64.getEncoder().encodeToString(Files.readAllBytes(file)));
        }
        String combined = body;
        for (String note : notes) combined += (combined.isEmpty() ? "" : "\n") + note;
        ObjectNode message = obj().put("role", "user");
        ArrayNode content = message.putArray("content");
        if (!combined.isEmpty()) content.addObject().put("type", "text").put("text", combined);
        content.addAll(images);
        return message;
    }

    /** Model rounds and tool calls for one submission. Runs on the turn thread. */
    private void turn(String turn, AnthropicConfig config, String baseUrl, String key) {
        String status = "completed";
        String error = null;
        int round = 0;
        long turnStart = System.nanoTime();
        promptTokens = 0;
        failedLimitLookups.clear();
        try {
            while (true) {
                round++;
                if (round > config.maxToolRounds) {
                    status = "limit";
                    error = "Stopped after " + config.maxToolRounds + " model rounds in one turn. Send a message to continue.";
                    break;
                }
                checkStop();
                Reply reply = request(turn, round, config, baseUrl, key);
                List<JsonNode> calls = toolUses(reply.message());
                if (calls.isEmpty()) break;
                results.clear();
                started.clear();
                if (!"tool_use".equals(reply.stopReason())) {
                    // The reply ended for another reason (max_tokens, for one) with calls in it; every
                    // call still needs a result before the next request, and none of them is run.
                    for (JsonNode call : calls) saveToolResult(turn, call, false,
                            "Not run: the reply stopped with " + reply.stopReason() + " before the call could be made.", false);
                    appendResults(calls);
                    break;
                }
                try {
                    for (JsonNode call : calls) runTool(turn, call, config);
                } catch (Exception stopped) {
                    // Every requested call needs a result before the next request. A started call whose
                    // result was not saved has an unknown outcome; it is reported, never run again.
                    for (JsonNode call : calls) {
                        String callId = call.path("id").asText();
                        if (results.containsKey(callId)) continue;
                        if (started.contains(callId)) saveToolResult(turn, call, false, UNKNOWN_OUTCOME, true);
                        else saveToolResult(turn, call, false, "Not run: the turn stopped before this call.", false);
                    }
                    appendResults(calls);
                    throw stopped;
                }
                appendResults(calls);
            }
        } catch (CancellationException stopped) {
            status = "interrupted";
        } catch (Exception failure) {
            status = "failed";
            error = message(failure);
            log.warn("Anthropic session {} turn {} failed: {}", sessionId, turn, error);
        }
        ObjectNode completed = obj().put("turn", turn).put("status", status).put("rounds", round);
        if (error != null) completed.put("error", error);
        record("local", event("anthropic/turnCompleted", completed));
        try {
            flushRecords();
            store.state(sessionId, "failed".equals(status) ? "failed" : "idle");
        } catch (Exception storageError) { storageFailure(storageError); }
        clearRequests();
        turnActive = false;
        // Like Claude Code, a failed turn is reported in the transcript and status, not a dialog.
        String summary = " · took " + TranscriptMeta.duration((System.nanoTime() - turnStart) / 1_000_000)
                + TranscriptMeta.context(promptTokens, config.contextWindow).replace(" | ", " · ");
        listener.status(switch (status) {
            case "completed" -> TURN_COMPLETED;
            case "interrupted" -> "Interrupted";
            case "limit" -> "Stopped at the tool-round limit";
            default -> "Claude API turn failed · see transcript";
        } + summary, false);
    }

    public static List<JsonNode> toolUses(JsonNode message) {
        List<JsonNode> calls = new ArrayList<>();
        for (JsonNode block : message.path("content"))
            if ("tool_use".equals(block.path("type").asText())) calls.add(block);
        return calls;
    }

    /** The results of one round's calls, in call order, as the single user message the API expects. */
    private void appendResults(List<JsonNode> calls) {
        ObjectNode user = obj().put("role", "user");
        ArrayNode content = user.putArray("content");
        for (JsonNode call : calls) {
            ObjectNode result = results.get(call.path("id").asText());
            if (result != null) content.add(result.deepCopy());
        }
        if (!content.isEmpty()) synchronized (messages) { messages.add(user); }
    }

    /**
     * The max_tokens to send: the configured number, else the model's own maximum from
     * GET /v1/models/{model}, looked up once per model and base URL and noted in the Raw tab.
     * The API requires a number, so when the lookup fails (a proxy without the models endpoint,
     * say) the fixed fallback is sent and the lookup is tried again on the next turn. Turn thread.
     */
    private int outputLimit(String turn, int round, AnthropicConfig config, String baseUrl, String key) throws Exception {
        if (config.maxTokens > 0) return config.maxTokens;
        String model = config.effectiveModel();
        String lookup = baseUrl + " " + model;
        Integer known = modelLimits.get(lookup);
        if (known != null) return known;
        if (failedLimitLookups.contains(lookup)) return AnthropicConfig.FALLBACK_MAX_TOKENS;
        AnthropicClient client = new AnthropicClient(baseUrl, key, config.betaHeaders);
        call = client;
        if (stopRequested) client.cancel();
        String failure;
        try {
            int limit = client.get("/v1/models/" + URLEncoder.encode(model, StandardCharsets.UTF_8)).path("max_tokens").asInt(0);
            if (limit > 0) {
                modelLimits.put(lookup, limit);
                trace("model-limit", turn, round, model + ": the model's maximum output is " + limit + " tokens");
                return limit;
            }
            failure = "the model listing gives no max_tokens";
        } catch (CancellationException stopped) {
            throw stopped;
        } catch (Exception error) {
            failure = message(error);
        } finally { call = null; }
        failedLimitLookups.add(lookup);
        log.warn("Anthropic session {}: no maximum output for {} ({}); sending {}", sessionId, model, failure, AnthropicConfig.FALLBACK_MAX_TOKENS);
        trace("model-limit", turn, round, model + ": could not look up the maximum output (" + failure + "); sending "
                + AnthropicConfig.FALLBACK_MAX_TOKENS + " for this turn");
        return AnthropicConfig.FALLBACK_MAX_TOKENS;
    }

    /** One streaming request; saves the complete assistant message (partial on Stop). */
    private Reply request(final String turn, final int round, AnthropicConfig config, String baseUrl, String key) throws Exception {
        ObjectNode body = config.requestOptions(outputLimit(turn, round, config, baseUrl, key));
        ObjectNode requestSettings = obj().put("turn", turn).put("round", round);
        for (String field : List.of("model", "max_tokens", "thinking", "output_config", "temperature"))
            if (body.has(field)) requestSettings.set(field, body.get(field));
        record("local", event("anthropic/request", requestSettings));
        flushRecords();
        checkStop();
        String system = config.systemMessage();
        if (!system.isEmpty()) {
            ObjectNode block = body.putArray("system").addObject().put("type", "text").put("text", system);
            if (config.promptCaching) block.putObject("cache_control").put("type", "ephemeral");
        }
        ArrayNode list = body.putArray("messages");
        synchronized (messages) { for (ObjectNode message : messages) list.add(message); }
        if (config.promptCaching && !list.isEmpty()) {
            // The latest message is the second breakpoint; the API looks back from it for the
            // prefix the previous round cached, so each tool round reuses the conversation so far.
            ObjectNode last = list.get(list.size() - 1).deepCopy();
            JsonNode content = last.path("content");
            if (content.isArray() && !content.isEmpty())
                ((ObjectNode) content.get(content.size() - 1)).putObject("cache_control").put("type", "ephemeral");
            list.set(list.size() - 1, last);
        }
        config.addTools(body, toolDefinitions);
        // The request body exactly as sent: system, messages and tools verbatim.
        trace("http-request", turn, round, baseUrl + "/v1/messages\n" + body.toPrettyString());
        final Accumulator reply = new Accumulator();
        AnthropicClient client = new AnthropicClient(baseUrl, key, config.betaHeaders);
        call = client;
        if (stopRequested) client.cancel();
        listener.status("Waiting for Claude", true);
        try {
            client.stream(body, new AnthropicClient.Listener() {
                private String phase = "";
                @Override public void opened(int status, String requestId) {
                    trace("http-response", turn, round, "HTTP " + status + (requestId.isEmpty() ? "" : " · request " + requestId));
                }
                @Override public void event(String name, JsonNode data) {
                    record("in", AnthropicAgent.event("anthropic/event", obj().put("turn", turn).put("round", round).put("event", name).set("data", data)));
                    reply.add(name, data);
                    // Publish only phase changes: thinking, then the visible reply or a tool request.
                    String next = phase;
                    if ("content_block_start".equals(data.path("type").asText())) {
                        switch (data.path("content_block").path("type").asText()) {
                            case "thinking", "redacted_thinking" -> next = "Claude is thinking";
                            case "text" -> next = "Claude is responding";
                            case "tool_use" -> next = "Claude is preparing a tool call";
                            default -> { }
                        }
                    }
                    if (!next.equals(phase)) { phase = next; listener.status(next, true); }
                }
                @Override public void other(String line) { trace("sse", turn, round, line); }
            });
        } catch (CancellationException stopped) {
            saveMessage(turn, round, reply, true, config);
            throw stopped;
        } finally { call = null; }
        if (reply.error != null) throw new IllegalStateException("Anthropic stream error: " + reply.error);
        return saveMessage(turn, round, reply, false, config);
    }

    private Reply saveMessage(String turn, int round, Accumulator reply, boolean interrupted, AnthropicConfig config) {
        ObjectNode assistant = reply.message(!interrupted);
        if (interrupted && assistant.path("content").isEmpty()) return new Reply(assistant, "interrupted");
        ObjectNode params = obj().put("turn", turn).put("round", round).put("stopReason", interrupted ? "interrupted" : reply.stopReason)
                .put("interrupted", interrupted).put("model", reply.model).put("responseId", reply.id)
                .put("contextWindow", config.contextWindow);
        params.set("message", assistant);
        if (reply.usage != null) {
            params.set("usage", reply.usage);
            promptTokens = reply.usage.path("input_tokens").asLong(0) + reply.usage.path("cache_creation_input_tokens").asLong(0)
                    + reply.usage.path("cache_read_input_tokens").asLong(0);
        }
        record("local", event("anthropic/message", params));
        ObjectNode visible = modelVisible(assistant, interrupted);
        if (visible != null) synchronized (messages) { messages.add(visible); }
        return new Reply(visible == null ? assistant : visible, interrupted ? "interrupted" : reply.stopReason);
    }

    private void runTool(String turn, JsonNode call, AnthropicConfig config) throws Exception {
        String name = call.path("name").asText();
        JsonNode input = call.path("input");
        checkStop();
        if (!config.autoApproveMcpTools && !approvedTools.contains(name)) {
            String decision = approve(turn, call);
            if ("acceptForSession".equals(decision)) approvedTools.add(name);
            if ("decline".equals(decision)) {
                saveToolResult(turn, call, false, "The user declined this tool call.", false);
                return;
            }
            if ("cancel".equals(decision)) {
                stopRequested = true;
                saveToolResult(turn, call, false, "Not run: the user cancelled the turn.", false);
                throw new CancellationException("Stopped");
            }
        }
        // The intent is durable before the tool can act; an unknown outcome is never retried.
        started.add(call.path("id").asText());
        record("local", event("anthropic/toolStart", obj().put("turn", turn).put("callId", call.path("id").asText())
                .put("name", name).set("input", input)));
        flushRecords();
        listener.status("Running " + name, true);
        ToolResult result;
        if (tools == null || !tools.getToolNames().contains(name) || "permission_prompt".equals(name)) {
            result = ToolResult.error("Unknown tool: " + name);
        } else if (!input.isObject()) {
            result = ToolResult.error("Tool input must be a JSON object: " + input);
        } else {
            try { result = tools.callTool(name, input); }
            catch (RuntimeException failure) { result = ToolResult.error("Tool failed: " + message(failure)); }
        }
        saveToolResult(turn, call, result.success(), result.text() == null ? "" : result.text(), false);
        listener.status("Claude is working", true);
    }

    private void saveToolResult(String turn, JsonNode call, boolean success, String text, boolean uncertain) {
        if (text.length() > MAX_TOOL_RESULT_CHARS)
            text = text.substring(0, MAX_TOOL_RESULT_CHARS) + "\n[UCAI truncated this tool result at " + MAX_TOOL_RESULT_CHARS + " characters.]";
        String callId = call.path("id").asText();
        ObjectNode block = toolResultBlock(callId, text, !success);
        results.put(callId, block);
        record("local", event("anthropic/toolResult", obj().put("turn", turn).put("callId", callId)
                .put("name", call.path("name").asText()).put("success", success)
                .put("uncertain", uncertain).set("block", block)));
    }

    public static ObjectNode toolResultBlock(String callId, String text, boolean error) {
        ObjectNode block = obj().put("type", "tool_result").put("tool_use_id", callId);
        if (!text.isEmpty()) block.put("content", text);
        if (error) block.put("is_error", true);
        return block;
    }

    /** Blocks the turn thread until the user answers; Stop cancels the wait. */
    private String approve(String turn, JsonNode call) throws Exception {
        String id = UUID.randomUUID().toString();
        ObjectNode params = obj().put("turn", turn).put("callId", call.path("id").asText())
                .put("tool", call.path("name").asText());
        params.set("arguments", call.path("input").deepCopy());
        ObjectNode shown = obj().put("id", id).put("method", "anthropic/tool_approval");
        shown.set("params", params);
        record("local", event("anthropic/toolApproval", shown));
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
                if (approval == null || approval.answer().isDone()) throw new IllegalStateException("This Claude request is no longer pending.");
                if (!response.isObject() || !List.of("accept", "acceptForSession", "decline", "cancel").contains(response.path("decision").asText()))
                    throw new IllegalArgumentException("Response must contain decision accept, acceptForSession, decline or cancel.");
                record("out", event("anthropic/toolApprovalResponse", obj().put("id", id.asText()).set("response", response)));
                flushRecords();
                requests.remove(id.asText(), approval);
                approval.answer().complete(response.deepCopy());
                listener.resolved(id);
                if (turnActive) listener.status("Claude is working", true);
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
        AnthropicClient current = call;
        if (current != null) current.cancel();
        for (Approval approval : requests.values()) approval.answer().complete(obj().put("decision", "cancel"));
        turnDone.get(60, TimeUnit.SECONDS);
    }

    @Override public CompletableFuture<Void> models(final Consumer<JsonNode> result) {
        return submit(new Work() {
            @Override public void run() throws Exception {
                if (data == null) load();
                String key = prepare();
                result.accept(new AnthropicClient(settings.effectiveBaseUrl(data.config().baseUrl), key, data.config().betaHeaders)
                        .get("/v1/models?limit=1000"));
            }
        });
    }

    /** Model and effort travel in every request body, so only the saved setting changes. */
    @Override public CompletableFuture<Void> setModel(final String model, final String effort) {
        return submit(new Work() {
            @Override public void run() throws Exception {
                if (isActive()) throw new IllegalStateException("Wait for Claude or stop the turn before changing the model.");
                if (lease == null) throw new IllegalStateException("This session does not own input.");
                reserveInput();
                AnthropicStore.Data current = store.load(sessionId);
                AnthropicConfig config = current.config();
                config.model = model == null ? "" : model.trim();
                config.effort = effort == null ? "" : effort.trim();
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
                if (!(value instanceof AnthropicConfig config)) throw new IllegalArgumentException("Expected Anthropic API settings.");
                if (isActive()) throw new IllegalStateException("Wait for Claude or stop the turn before changing settings.");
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
        journal.add(new AnthropicStore.Write(direction, payload.deepCopy()));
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
            List<AnthropicStore.Write> batch = new ArrayList<>();
            for (AnthropicStore.Write entry : journal) { batch.add(entry); if (batch.size() == 100) break; }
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
        AnthropicClient current = call;
        if (current != null) current.cancel();
        report("PostgreSQL could not save Anthropic events. The turn was stopped; retry closing to save pending events. " + message(error));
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

    private void report(String text) { log.warn("Anthropic session {}: {}", sessionId, text); listener.failure(text); }
    private static String message(Throwable error) {
        while (error.getCause() != null && error.getCause() != error) error = error.getCause();
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
    private static ObjectNode obj() { return JSON.createObjectNode(); }
    private static ObjectNode event(String method, JsonNode params) { return obj().put("method", method).set("params", params); }
    public static ObjectNode emptyDraft() { ObjectNode value = obj().put("text", ""); value.putArray("files"); return value; }

    /**
     * Combines the streamed events of one response into the assistant message the API would have
     * returned unstreamed: content blocks in index order, each built from its start event and deltas.
     */
    public static final class Accumulator {
        final Map<Integer, ObjectNode> blocks = new LinkedHashMap<>();
        final Map<Integer, StringBuilder> partialInputs = new LinkedHashMap<>();
        public String stopReason = "";
        public String model = "";
        public String id = "";
        public ObjectNode usage;
        public String error;

        public void add(String name, JsonNode data) {
            switch (data.path("type").asText(name)) {
                case "message_start" -> {
                    JsonNode message = data.path("message");
                    if (message.path("id").isTextual()) id = message.path("id").asText();
                    if (message.path("model").isTextual()) model = message.path("model").asText();
                    if (message.path("usage").isObject()) mergeUsage(message.path("usage"));
                }
                case "content_block_start" -> {
                    int index = data.path("index").asInt(blocks.size());
                    ObjectNode block = data.path("content_block").isObject() ? (ObjectNode) data.path("content_block").deepCopy() : obj();
                    blocks.put(index, block);
                    if ("tool_use".equals(block.path("type").asText())) partialInputs.put(index, new StringBuilder());
                }
                case "content_block_delta" -> {
                    int index = data.path("index").asInt(-1);
                    ObjectNode block = blocks.get(index);
                    if (block == null) return;
                    JsonNode delta = data.path("delta");
                    switch (delta.path("type").asText()) {
                        case "text_delta" -> block.put("text", block.path("text").asText() + delta.path("text").asText());
                        case "thinking_delta" -> block.put("thinking", block.path("thinking").asText() + delta.path("thinking").asText());
                        case "signature_delta" -> block.put("signature", delta.path("signature").asText());
                        case "input_json_delta" -> partialInputs.computeIfAbsent(index, k -> new StringBuilder())
                                .append(delta.path("partial_json").asText());
                        default -> { }
                    }
                }
                case "message_delta" -> {
                    if (data.path("delta").path("stop_reason").isTextual()) stopReason = data.path("delta").path("stop_reason").asText();
                    if (data.path("usage").isObject()) mergeUsage(data.path("usage"));
                }
                case "error" -> error = data.path("error").toString();
                default -> { }
            }
        }

        /** message_start reports the input side, message_delta the output side and any later input figures. */
        private void mergeUsage(JsonNode value) {
            if (usage == null) usage = obj();
            usage.setAll((ObjectNode) value);
        }

        /**
         * The assistant message. A completed stream yields every block with each tool call's input
         * parsed from its JSON deltas; a stopped stream keeps the blocks as far as they got and
         * drops tool calls, since a partial call is never run.
         */
        public ObjectNode message(boolean complete) {
            ObjectNode message = obj().put("role", "assistant");
            ArrayNode content = message.putArray("content");
            for (Map.Entry<Integer, ObjectNode> entry : blocks.entrySet()) {
                ObjectNode block = entry.getValue().deepCopy();
                if ("tool_use".equals(block.path("type").asText())) {
                    if (!complete) continue;
                    StringBuilder partial = partialInputs.get(entry.getKey());
                    String json = partial == null ? "" : partial.toString().strip();
                    if (!json.isEmpty()) {
                        JsonNode input;
                        try { input = JSON.readTree(json); }
                        catch (Exception invalid) { throw new IllegalStateException("Tool input for " + block.path("name").asText() + " was not valid JSON: " + json); }
                        if (!input.isObject()) throw new IllegalStateException("Tool input for " + block.path("name").asText() + " was not a JSON object.");
                        block.set("input", input);
                    } else if (!block.path("input").isObject()) block.set("input", obj());
                }
                content.add(block);
            }
            return message;
        }
    }
}
