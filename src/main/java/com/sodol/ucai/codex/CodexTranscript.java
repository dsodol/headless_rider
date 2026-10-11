package com.sodol.ucai.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.subapps.codex_ui.CodexAppServerClient;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Entry;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Kind;
import com.sodol.japp.subapps.headless_rider.TranscriptView;
import com.sodol.ucai.session.ModelState;

import java.util.ArrayDeque;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Deterministic display projection of persisted app-server events; no SWT or database writes. */
public final class CodexTranscript implements TranscriptView.IncrementalSource {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private boolean firstRead = true;
    private final CodexStore store;
    private final UUID sessionId;
    private final Map<String, ObjectNode> items = new LinkedHashMap<>();
    private final CodexModelState models = new CodexModelState();
    private final Map<String, ModelState> itemModels = new LinkedHashMap<>();
    private final Map<String, String> userIds = new LinkedHashMap<>();
    private final ArrayDeque<String> pendingUsers = new ArrayDeque<>();
    private final Map<String, String> submittedText = new LinkedHashMap<>();
    private final java.util.Set<String> completedItems = new java.util.HashSet<>();
    /** Footer data, as in HR: turn start for "took", and context usage patched onto the latest reply. */
    private final Map<String, java.time.Instant> turnStarts = new LinkedHashMap<>();
    private final Map<String, String> tookByItem = new LinkedHashMap<>();
    private final Map<String, String> contextByItem = new LinkedHashMap<>();
    private final Map<String, String> lastReply = new LinkedHashMap<>();
    /** First display time per item, so a later usage update keeps the reply's own timestamp. */
    private final Map<String, String> itemTimes = new LinkedHashMap<>();
    private java.time.Instant lastSubmission;
    /** Model id to its advertised default effort, so an unpinned effort can be named. */
    private volatile Map<String, String> modelDefaults = Map.of();
    private long cursor;
    private boolean all;
    /** Set from the UI thread while a read runs on the projection's worker. */
    private volatile boolean streaming = true;

    @Override public void setStreaming(boolean streaming) { this.streaming = streaming; }

    /** Set from the catalogue once it is known; display only, so it never resets the cursor. */
    public void setModelDefaults(Map<String, String> defaults) {
        modelDefaults = defaults == null ? Map.of() : Map.copyOf(defaults);
    }

    public CodexTranscript(CodexStore store, UUID sessionId) {
        this.store = store;
        this.sessionId = sessionId;
    }

    /** In-memory native history for previews. Uses the same item projection as imported/live history. */
    public static TranscriptView.IncrementalSource snapshot(JsonNode thread) {
        CodexHistory.validateThread(thread);
        final ObjectNode envelope = CodexAppServerClient.obj().put("method", "ucai/thread");
        envelope.set("params", thread.deepCopy());
        final java.time.Instant time = thread.path("createdAt").canConvertToLong()
                ? java.time.Instant.ofEpochSecond(thread.path("createdAt").longValue()) : java.time.Instant.EPOCH;
        return new TranscriptView.IncrementalSource() {
            @Override public TranscriptView.Batch read(long cursor, boolean showAll) throws Exception {
                if (cursor != 0) return new TranscriptView.Batch(java.util.List.of(), cursor);
                Map<String, TranscriptView.Update> updates = new LinkedHashMap<>();
                new CodexTranscript(null, null).project(new CodexStore.Event(1, time, "local", envelope), showAll, updates);
                if (updates.isEmpty()) return note("No displayable conversation items in this saved session.", false).read(0, showAll);
                return new TranscriptView.Batch(java.util.List.copyOf(updates.values()), 1);
            }
        };
    }

    /** Placeholder/error text uses the shared transcript renderer too. */
    public static TranscriptView.IncrementalSource note(final String text, final boolean error) {
        return new TranscriptView.IncrementalSource() {
            @Override public TranscriptView.Batch read(long cursor, boolean showAll) throws Exception {
                return new TranscriptView.Batch(cursor == 0 ? java.util.List.of(
                        new TranscriptView.Update("preview:note", new Entry(Kind.SYSTEM, text, null, null, error, "")))
                        : java.util.List.of(), 1);
            }
        };
    }

    @Override public TranscriptView.Batch read(long from, boolean showAll) throws Exception {
        if (from != cursor || all != showAll) {
            firstRead = true;
            log.debug("Codex transcript {}: reset, requestedCursor={}, previousCursor={}, showAll={}", sessionId, from, cursor, showAll);
            items.clear();
            models.clear();
            itemModels.clear();
            completedItems.clear();
            userIds.clear();
            pendingUsers.clear();
            submittedText.clear();
            turnStarts.clear();
            tookByItem.clear();
            contextByItem.clear();
            lastReply.clear();
            itemTimes.clear();
            lastSubmission = null;
            cursor = 0;
            all = showAll;
            if (from != 0) throw new IllegalStateException("Reload the transcript to reset its cursor.");
        }
        Map<String, TranscriptView.Update> updates = new LinkedHashMap<>();
        var events = store.events(sessionId, from, 1000);
        for (CodexStore.Event event : events) {
            try { project(event, showAll, updates); }
            catch (RuntimeException error) {
                log.warn("Codex transcript {}: projection failed at event {}", sessionId, event.sequence(), error);
                put(updates, "event:" + event.sequence(), Kind.SYSTEM,
                        "Could not display Codex event " + event.sequence() + ": " + error.getMessage()
                                + (showAll ? "\n" + event.payload().toPrettyString() : ""),
                        null, null, true, com.sodol.ucai.session.TranscriptMeta.time(event.time()));
            }
            cursor = event.sequence();
        }
        if (firstRead || !events.isEmpty())
            log.debug("Codex transcript {}: read cursor {} -> {}, events={}, displayUpdates={}, showAll={}",
                    sessionId, from, cursor, events.size(), updates.size(), showAll);
        firstRead = false;
        return new TranscriptView.Batch(new ArrayList<>(updates.values()), cursor);
    }

    /** Public for protocol fixture checks without starting Codex, SWT or PostgreSQL. */
    public void project(CodexStore.Event event, boolean showAll, Map<String, TranscriptView.Update> out) {
        JsonNode envelope = event.payload();
        String method = envelope.path("method").asText();
        if ("ucai/raw".equals(method)) return; // Raw tab owns transport/process observations.
        JsonNode params = envelope.path("params");
        ModelState state = models.observe(envelope, event.direction());
        String meta = com.sodol.ucai.session.TranscriptMeta.time(event.time());
        String eventMeta = meta + state.footer();
        String eventId = "event:" + event.sequence();
        if ("ucai/submission".equals(method)) {
            lastSubmission = event.time();
            String id = "user:" + params.path("id").asText();
            pendingUsers.addLast(id);
            submittedText.put(id, inputText(params.path("input")));
            put(out, id, Kind.USER, inputText(params.path("input")), null, null, false, eventMeta);
            return;
        }
        if ("ucai/submissionFailed".equals(method)) {
            String id = "user:" + params.path("id").asText();
            pendingUsers.remove(id);
            put(out, id, Kind.SYSTEM, "Submission was not confirmed. Review the resumed transcript before resending.\n"
                    + submittedText.getOrDefault(id, "") + "\n" + params.path("message").asText(), null, null, true, eventMeta);
            return;
        }
        if ("ucai/interrupted".equals(method)) {
            put(out, eventId, Kind.SYSTEM, "Interrupted by you.", null, null, false, eventMeta);
            return;
        }
        if ("ucai/error".equals(method) || "error".equals(method)) {
            String text = "ucai/error".equals(method) ? params.path("message").asText()
                    : params.path("error").path("message").asText(params.toPrettyString());
            put(out, eventId, Kind.SYSTEM, text, null, null, true, eventMeta);
            return;
        }
        if ("ucai/thread".equals(method)) {
            for (JsonNode turn : params.path("turns")) {
                String turnId = turn.path("id").asText();
                String time = turn.path("startedAt").canConvertToLong()
                        ? com.sodol.ucai.session.TranscriptMeta.time(java.time.Instant.ofEpochSecond(turn.path("startedAt").longValue())) : meta;
                for (JsonNode item : turn.path("items")) {
                    item(item, turnId, time, showAll, false, out);
                    if (!"inProgress".equals(turn.path("status").asText()))
                        completedItems.add(turnId + ":" + item.path("id").asText());
                }
            }
            return;
        }
        if (!"in".equals(event.direction())) {
            if (showAll && !"ucai/response".equals(method))
                put(out, eventId, Kind.SYSTEM, envelope.toPrettyString(), null, null, false, eventMeta);
            return;
        }
        String turn = params.path("turnId").asText();
        if ("model/rerouted".equals(method) || "thread/settings/updated".equals(method)) {
            String affected = "model/rerouted".equals(method) ? turn : models.activeTurn(params.path("threadId").asText());
            if (!affected.isEmpty()) for (var entry : items.entrySet()) {
                String key = entry.getKey();
                if (!key.startsWith(affected + ":") || completedItems.contains(key)) continue;
                itemModels.put(key, models.turn(affected, true));
                render(key, entry.getValue(), itemTimes.getOrDefault(key, meta), showAll, out);
            }
            if ("model/rerouted".equals(method)) return;
        }
        if ("turn/started".equals(method)) {
            // The submission time covers queueing; the native turn start is the fallback.
            turnStarts.putIfAbsent(params.path("turn").path("id").asText(), lastSubmission == null ? event.time() : lastSubmission);
        }
        if ("thread/tokenUsage/updated".equals(method)) {
            String reply = lastReply.get(turn);
            JsonNode usage = params.path("tokenUsage");
            String context = com.sodol.ucai.session.TranscriptMeta.context(usage.path("last").path("inputTokens").asLong(0),
                    usage.path("modelContextWindow").asLong(0));
            if (reply != null && !context.isEmpty() && items.containsKey(reply)) {
                contextByItem.put(reply, context);
                render(reply, items.get(reply), itemTimes.getOrDefault(reply, meta), showAll, out);
            }
            return;
        }
        if ("item/started".equals(method) || "item/completed".equals(method)) {
            String key = turn + ":" + params.path("item").path("id").asText();
            if ("item/started".equals(method) && completedItems.contains(key)) return;
            if ("item/completed".equals(method) && "agentMessage".equals(params.path("item").path("type").asText())) {
                java.time.Instant start = turnStarts.get(turn);
                if (start != null) tookByItem.put(key, com.sodol.ucai.session.TranscriptMeta.took(
                        java.time.Duration.between(start, event.time()).toMillis()));
                lastReply.put(turn, key);
            }
            itemTimes.putIfAbsent(key, meta);
            item(params.path("item"), turn, meta, showAll, true, out);
            if ("item/completed".equals(method)) completedItems.add(key);
            return;
        }
        if (method.startsWith("item/") && (method.endsWith("/delta") || method.endsWith("Delta")
                || method.endsWith("PartAdded"))) {
            String key = turn + ":" + params.path("itemId").asText();
            if (completedItems.contains(key)) return;
            ObjectNode item = items.get(key);
            if (item == null) {
                item = CodexAppServerClient.obj().put("id", params.path("itemId").asText())
                        .put("type", method.contains("agentMessage") ? "agentMessage"
                                : method.contains("reasoning") ? "reasoning"
                                : method.contains("commandExecution") ? "commandExecution" : "plan");
                items.put(key, item);
            }
            String delta = params.path("delta").asText();
            if (method.contains("reasoning")) {
                if (method.contains("textDelta") && !method.contains("summaryTextDelta")) {
                    item.put("_rawReasoning", item.path("_rawReasoning").asText() + delta);
                } else {
                    ArrayNode summaries = item.withArray("summary");
                    int index = params.path("summaryIndex").asInt();
                    if (index < 0 || index > 10000) return;
                    while (summaries.size() <= index) summaries.add("");
                    summaries.set(index, com.fasterxml.jackson.databind.node.TextNode.valueOf(summaries.path(index).asText() + delta));
                }
            } else {
                String field = method.contains("outputDelta") ? "aggregatedOutput" : "text";
                item.put(field, item.path(field).asText() + delta);
            }
            itemTimes.putIfAbsent(key, meta);
            itemModels.putIfAbsent(key, models.turn(turn, true));
            // The item keeps growing either way; with streaming off, item/completed draws it once.
            if (streaming) render(key, item, itemTimes.get(key), showAll, out);
            return;
        }
        if ("turn/plan/updated".equals(method)) {
            StringBuilder text = new StringBuilder(params.path("explanation").asText());
            for (JsonNode step : params.path("plan"))
                text.append("\n").append(step.path("status").asText()).append(": ").append(step.path("step").asText());
            put(out, "plan:" + turn, Kind.SUMMARY, text.toString().trim(), null, null, false, eventMeta);
            return;
        }
        if ("turn/diff/updated".equals(method)) {
            put(out, "diff:" + turn, Kind.SUMMARY, params.path("diff").asText(), null, null, false, eventMeta);
            return;
        }
        if (envelope.has("id") && !envelope.get("id").isNull()) {
            put(out, eventId, Kind.SYSTEM, "Input requested: " + method + "\n" + params.toPrettyString(),
                    null, null, false, eventMeta);
        } else if ("turn/completed".equals(method)) {
            JsonNode completed = params.path("turn");
            for (JsonNode item : completed.path("items")) {
                String turnId = completed.path("id").asText();
                item(item, turnId, meta, showAll, true, out);
                completedItems.add(turnId + ":" + item.path("id").asText());
            }
            if (!"completed".equals(completed.path("status").asText()))
                put(out, eventId, Kind.SYSTEM, "Turn " + completed.path("status").asText() + "\n"
                        + completed.path("error").toPrettyString(), null, null, true, eventMeta);
        } else if (showAll) {
            put(out, eventId, Kind.SYSTEM, envelope.toPrettyString(), null, null, false, eventMeta);
        }
    }

    private void item(JsonNode node, String turn, String meta, boolean showAll, boolean live,
                      Map<String, TranscriptView.Update> out) {
        if (!node.isObject() || node.path("id").asText().isEmpty()) return;
        String key = turn + ":" + node.path("id").asText();
        ObjectNode value = (ObjectNode) node.deepCopy();
        items.put(key, value);
        itemTimes.putIfAbsent(key, meta);
        itemModels.putIfAbsent(key, models.turn(turn, live));
        if ("userMessage".equals(value.path("type").asText()) && !userIds.containsKey(key)) {
            String match = null;
            String text = inputText(value.path("content"));
            for (String pending : pendingUsers) if (text.equals(submittedText.get(pending))) { match = pending; break; }
            if (match != null) pendingUsers.remove(match);
            userIds.put(key, match == null ? "item:" + key : match);
        }
        render(key, value, itemTimes.get(key), showAll, out);
    }

    private void render(String key, JsonNode item, String meta, boolean showAll, Map<String, TranscriptView.Update> out) {
        meta += itemModels.getOrDefault(key, ModelState.UNKNOWN).footer(modelDefaults);
        String id = "item:" + key;
        String type = item.path("type").asText();
        switch (type) {
            case "userMessage" -> put(out, userIds.getOrDefault(key, id), Kind.USER,
                    inputText(item.path("content")), null, null, false, meta);
            case "agentMessage" -> put(out, id, Kind.ASSISTANT, item.path("text").asText(), null, null, false,
                    meta + (item.hasNonNull("phase") ? " · " + item.path("phase").asText() : "")
                            + tookByItem.getOrDefault(key, "") + contextByItem.getOrDefault(key, ""));
            case "reasoning" -> {
                StringBuilder text = new StringBuilder();
                for (JsonNode summary : item.path("summary")) {
                    if (!text.isEmpty()) text.append("\n\n");
                    text.append(summary.isTextual() ? summary.asText() : summary.path("text").asText());
                }
                if (showAll) {
                    if (item.has("_rawReasoning")) text.append("\n").append(item.path("_rawReasoning").asText());
                    for (JsonNode block : item.path("content"))
                        text.append("\n").append(block.isTextual() ? block.asText() : block.path("text").asText(block.toString()));
                }
                if (!text.isEmpty()) put(out, id, Kind.THINKING, text.toString(), null, null, false, meta);
            }
            case "plan" -> put(out, id, Kind.SUMMARY, item.path("text").asText(), null, null, false, meta);
            case "commandExecution", "fileChange", "mcpToolCall", "dynamicToolCall", "collabToolCall",
                 "webSearch", "imageView", "functionCallOutput" -> {
                String name = switch (type) {
                    case "commandExecution" -> "Bash";
                    case "mcpToolCall" -> "mcp__" + item.path("server").asText() + "__" + item.path("tool").asText();
                    default -> type;
                };
                ObjectNode call = (ObjectNode) item.deepCopy();
                call.remove(java.util.List.of("aggregatedOutput", "result", "error", "exitCode", "durationMs"));
                String input = "mcpToolCall".equals(type) ? item.path("arguments").toString() : call.toPrettyString();
                put(out, id, Kind.TOOL_USE, input, name, key, false, meta);
                String output = switch (type) {
                    case "commandExecution" -> item.path("aggregatedOutput").asText()
                            + (item.hasNonNull("exitCode") ? "\nExit code: " + item.path("exitCode").asInt() : "");
                    case "mcpToolCall" -> item.hasNonNull("error") ? item.path("error").toPrettyString()
                            : item.hasNonNull("result") ? item.path("result").toPrettyString() : "";
                    default -> item.toPrettyString();
                };
                boolean error = "failed".equals(item.path("status").asText()) || item.hasNonNull("error")
                        || (item.hasNonNull("exitCode") && item.path("exitCode").asInt() != 0);
                if (!output.isEmpty()) put(out, id + ":result", Kind.TOOL_RESULT, output, null, key, error, meta);
            }
            case "contextCompaction" -> put(out, id, Kind.SUMMARY, "Codex compacted the conversation.", null, null, false, meta);
            default -> {
                if (showAll) put(out, id, Kind.SYSTEM, item.toPrettyString(), null, null, false, meta);
            }
        }
    }

    public static String inputText(JsonNode content) {
        StringBuilder result = new StringBuilder();
        for (JsonNode input : content) {
            if (!result.isEmpty()) result.append("\n");
            if ("text".equals(input.path("type").asText())) result.append(input.path("text").asText());
            else if (input.has("path")) result.append("[Attachment: ").append(input.path("path").asText()).append("]");
            else if (input.has("url")) result.append("[Image: ").append(input.path("url").asText()).append("]");
            else result.append(input.toString());
        }
        return result.toString();
    }

    private static void put(Map<String, TranscriptView.Update> out, String id, Kind kind, String text,
                            String tool, String toolId, boolean error, String meta) {
        out.put(id, new TranscriptView.Update(id, new Entry(kind, text, tool, toolId, error, meta)));
    }
}
