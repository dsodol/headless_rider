package com.sodol.ucai.claude;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Entry;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Kind;
import com.sodol.japp.subapps.headless_rider.ClaudeCodeClient;
import com.sodol.japp.subapps.headless_rider.TranscriptView;
import com.sodol.ucai.session.ModelState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Projects saved Claude events into HR's shared transcript, with stable streaming/mirror identities. */
public final class ClaudeTranscript implements TranscriptView.IncrementalSource {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private boolean firstRead = true;
    private final ClaudeStore store;
    private final UUID sessionId;
    private final Map<String, String> streams = new LinkedHashMap<>();
    private final ClaudeModelState models = new ClaudeModelState();
    private final Map<String, ModelState> toolModels = new LinkedHashMap<>();
    private final Map<String, String> messageTimes = new LinkedHashMap<>();
    private final Map<String, Map<Integer, ObjectNode>> blocks = new LinkedHashMap<>();
    private final java.util.Set<String> finished = new java.util.HashSet<>();
    /** Footer data, as in HR: "took" from the submission, context from usage, window from the result. */
    private java.time.Instant eventTime = java.time.Instant.EPOCH;
    private java.time.Instant turnStart;
    private long contextWindow;
    private String lastTextId, lastText, lastTextMeta;
    private long lastTokens;
    private long cursor;
    private boolean all;
    /** A stop was journalled and its turn has not reported yet. */
    private boolean stopRequested;
    /** Event being projected, stamped on everything it produces so items can locate their raw. */
    private long sequence;

    public ClaudeTranscript(ClaudeStore store, UUID sessionId) { this.store = store; this.sessionId = sessionId; }

    @Override public TranscriptView.Batch read(long from, boolean showAll) throws Exception {
        if (from != cursor || all != showAll) {
            firstRead = true;
            log.debug("Claude transcript {}: reset, requestedCursor={}, previousCursor={}, showAll={}", sessionId, from, cursor, showAll);
            streams.clear(); blocks.clear(); finished.clear();
            models.clear(); toolModels.clear(); messageTimes.clear();
            turnStart = null; contextWindow = 0; lastTextId = null; lastTokens = 0;
            stopRequested = false;
            cursor = 0; all = showAll;
            if (from != 0) throw new IllegalStateException("Reload the transcript to reset its cursor.");
        }
        Map<String, TranscriptView.Update> updates = new LinkedHashMap<>();
        var events = store.events(sessionId, from, 1000);
        for (ClaudeStore.Event event : events) {
            try { project(event, showAll, updates); }
            catch (RuntimeException error) {
                log.warn("Claude transcript {}: projection failed at event {}", sessionId, event.sequence(), error);
                put(updates, "error:" + event.sequence(), Kind.SYSTEM,
                        "Could not display Claude event " + event.sequence() + ": " + error.getMessage(), null, null, true, com.sodol.ucai.session.TranscriptMeta.time(event.time()));
            }
            cursor = event.sequence();
        }
        if (firstRead || !events.isEmpty())
            log.debug("Claude transcript {}: read cursor {} -> {}, events={}, displayUpdates={}, showAll={}",
                    sessionId, from, cursor, events.size(), updates.size(), showAll);
        firstRead = false;
        return new TranscriptView.Batch(new ArrayList<>(updates.values()), cursor);
    }

    public void project(ClaudeStore.Event event, boolean showAll, Map<String, TranscriptView.Update> out) {
        sequence = event.sequence();
        JsonNode value = event.payload();
        String method = value.path("method").asText();
        models.observe(value, event.direction());
        if ("ucai/modelSettings".equals(method)) return;
        if ("ucai/raw".equals(method)) return; // Raw tab owns transport/process observations.
        String meta = com.sodol.ucai.session.TranscriptMeta.time(event.time());
        String eventMeta = meta + models.current(value).footer();
        String key = "event:" + event.sequence();
        eventTime = event.time();
        if ("ucai/submission".equals(method)) {
            turnStart = event.time(); stopRequested = false;
            message(value.path("params"), key, meta, false, showAll, out);
            return;
        }
        if ("ucai/channel".equals(method)) {
            put(out, key, Kind.CHANNEL, value.path("params").path("text").asText(), null, null, false, eventMeta);
            return;
        }
        if ("ucai/submissionFailed".equals(method)) {
            put(out, key, Kind.SYSTEM, "Submission was not confirmed. Inspect the saved conversation before resending.\n"
                    + value.path("params").path("message").asText(), null, null, true, eventMeta);
            return;
        }
        if ("ucai/interrupted".equals(method)) {
            stopRequested = true;
            put(out, key, Kind.SYSTEM, "Interrupted by you.", null, null, false, eventMeta);
            return;
        }
        if ("ucai/error".equals(method)) {
            put(out, key, Kind.SYSTEM, value.path("params").path("message").asText(), null, null, true, eventMeta); return;
        }
        if (!"in".equals(event.direction())) {
            if (showAll) put(out, key, Kind.SYSTEM, value.toPrettyString(), null, null, false, eventMeta);
            return;
        }
        switch (value.path("type").asText()) {
            case "transcript_mirror" -> {
                int index = 0;
                for (JsonNode entry : value.path("entries")) {
                    String type = entry.path("type").asText();
                    if ("user".equals(type) || "assistant".equals(type))
                        message(entry, key + ":" + index, meta, true, showAll, out);
                    else if (showAll) put(out, "mirror:" + entry.path("uuid").asText(key + ":" + index),
                            Kind.SYSTEM, entry.toPrettyString(), null, null, false, eventMeta);
                    index++;
                }
            }
            case "user", "assistant" -> message(value, key, meta, false, showAll, out);
            case "stream_event" -> stream(value, key, meta, showAll, out);
            case "result" -> {
                // The window is known only from the result; complete the last reply's context footer.
                for (JsonNode usage : value.path("modelUsage")) contextWindow = Math.max(contextWindow, usage.path("contextWindow").asLong(0));
                if ("root".equals(ClaudeModelState.channel(value)) && lastTextId != null && contextWindow > 0)
                    put(out, lastTextId, Kind.ASSISTANT, lastText, null, null, false,
                            lastTextMeta + com.sodol.ucai.session.TranscriptMeta.context(lastTokens, contextWindow));
                boolean error = value.path("is_error").asBoolean() || !"success".equals(value.path("subtype").asText());
                // A turn you stopped ends as error_during_execution: that is the stop, not a fault,
                // and "Interrupted by you." has already reported it.
                if (error && stopRequested) error = false;
                stopRequested = false;
                if (error || showAll) put(out, key, Kind.SYSTEM,
                        error ? "Claude turn failed: " + value.path("subtype").asText() + "\n"
                                + value.path("errors").toPrettyString() + "\n" + value.path("result").asText()
                                : value.toPrettyString(), null, null, error, eventMeta);
            }
            case "control_request" -> put(out, key, Kind.SYSTEM, "Response requested: "
                    + value.path("request").path("subtype").asText() + "\n" + value.path("request").toPrettyString(), null, null, false, eventMeta);
            default -> {
                if (showAll) put(out, key, Kind.SYSTEM, value.toPrettyString(), null, null, false, eventMeta);
            }
        }
    }

    private void message(JsonNode envelope, String fallback, String meta, boolean historical, boolean showAll,
                         Map<String, TranscriptView.Update> out) {
        JsonNode message = envelope.path("message");
        String role = message.path("role").asText(envelope.path("type").asText());
        String id = "assistant".equals(role) ? message.path("id").asText(envelope.path("uuid").asText(fallback))
                : envelope.path("uuid").asText(fallback);
        JsonNode content = message.path("content");
        if (envelope.path("timestamp").isTextual()) {
            try { meta = com.sodol.ucai.session.TranscriptMeta.time(java.time.Instant.parse(envelope.path("timestamp").asText())); }
            catch (RuntimeException invalid) { /* Keep the saved event time. */ }
        }
        ModelState settings = models.message(id, message, envelope, historical);
        messageTimes.putIfAbsent(id, meta);
        String time = messageTimes.get(id);
        meta = time + settings.footer();
        if ("user".equals(role)) {
            StringBuilder text = new StringBuilder();
            if (content.isTextual()) text.append(content.asText());
            else for (JsonNode block : content) {
                if ("tool_result".equals(block.path("type").asText())) {
                    String toolId = block.path("tool_use_id").asText();
                    put(out, "tool:" + toolId + ":result", Kind.TOOL_RESULT, contentText(block.path("content")),
                            null, toolId, block.path("is_error").asBoolean(),
                            time + toolModels.getOrDefault(toolId, settings).footer());
                } else {
                    if (!text.isEmpty()) text.append("\n");
                    text.append(contentText(block));
                }
            }
            if (!text.isEmpty()) put(out, "user:" + id, Kind.USER, text.toString(), null, null, false, meta);
            return;
        }
        if (!"assistant".equals(role) || !content.isArray()) return;
        Map<Integer, ObjectNode> saved = blocks.computeIfAbsent(id, new java.util.function.Function<String, Map<Integer, ObjectNode>>() {
            @Override public Map<Integer, ObjectNode> apply(String ignored) { return new LinkedHashMap<>(); }
        });
        java.util.Set<Integer> matched = new java.util.HashSet<>();
        for (JsonNode block : content) {
            if (!block.isObject()) continue;
            Integer match = null;
            for (var entry : saved.entrySet()) {
                if (matched.contains(entry.getKey())) continue;
                JsonNode previous = entry.getValue();
                if (!block.path("type").equals(previous.path("type"))) continue;
                if (block.has("id") ? block.path("id").equals(previous.path("id"))
                        : blockText(previous).equals(blockText(block)) || (!finished.contains(id + ":" + entry.getKey())
                        && blockText(block).startsWith(blockText(previous)))) {
                    match = entry.getKey(); break;
                }
            }
            if (match == null) match = saved.isEmpty() ? 0 : java.util.Collections.max(saved.keySet()) + 1;
            matched.add(match);
            saved.put(match, (ObjectNode) block.deepCopy());
            finished.add(id + ":" + match);
            if ("text".equals(block.path("type").asText())) {
                JsonNode usage = message.path("usage");
                long tokens = usage.path("input_tokens").asLong(0) + usage.path("cache_creation_input_tokens").asLong(0)
                        + usage.path("cache_read_input_tokens").asLong(0);
                String textId = "message:" + id + ":" + match;
                String text = block.path("text").asText();
                String textMeta = meta + (historical || turnStart == null || eventTime.isBefore(turnStart) ? ""
                        : com.sodol.ucai.session.TranscriptMeta.took(java.time.Duration.between(turnStart, eventTime).toMillis()));
                if ("root".equals(ClaudeModelState.channel(envelope))) {
                    lastTokens = tokens; lastTextId = textId; lastText = text; lastTextMeta = textMeta;
                }
                put(out, textId, Kind.ASSISTANT, text, null, null, false,
                        textMeta + com.sodol.ucai.session.TranscriptMeta.context(tokens, contextWindow));
            } else render(id, match, block, meta, showAll, out);
        }
    }

    private void stream(JsonNode envelope, String fallback, String meta, boolean showAll,
                        Map<String, TranscriptView.Update> out) {
        JsonNode event = envelope.path("event");
        String channel = ClaudeModelState.channel(envelope);
        String type = event.path("type").asText();
        if ("message_start".equals(type)) {
            String id = event.path("message").path("id").asText(fallback);
            models.message(id, event.path("message"), envelope, false);
            messageTimes.putIfAbsent(id, meta);
            streams.put(channel, id);
            blocks.putIfAbsent(id, new LinkedHashMap<>());
            return;
        }
        String id = streams.get(channel);
        if (id == null) return;
        int index = event.path("index").asInt();
        if (index < 0 || index > 10000 || finished.contains(id + ":" + index)) return;
        Map<Integer, ObjectNode> current = blocks.get(id);
        if ("content_block_start".equals(type) && event.path("content_block").isObject())
            current.put(index, (ObjectNode) event.path("content_block").deepCopy());
        ObjectNode block = current.get(index);
        if (block == null) return;
        if ("content_block_delta".equals(type)) {
            JsonNode delta = event.path("delta");
            switch (delta.path("type").asText()) {
                case "text_delta" -> block.put("text", block.path("text").asText() + delta.path("text").asText());
                case "thinking_delta" -> block.put("thinking", block.path("thinking").asText() + delta.path("thinking").asText());
                case "input_json_delta" -> block.put("_partialInput", block.path("_partialInput").asText() + delta.path("partial_json").asText());
                default -> { }
            }
        }
        render(id, index, block, messageTimes.getOrDefault(id, meta) + models.message(id).footer(), showAll, out);
    }
    private static String blockText(JsonNode block) {
        return block.path("type").asText().equals("thinking") ? block.path("thinking").asText() : block.path("text").asText();
    }
    private void render(String message, int index, JsonNode block, String meta, boolean showAll,
                        Map<String, TranscriptView.Update> out) {
        String id = "message:" + message + ":" + index;
        switch (block.path("type").asText()) {
            case "text" -> put(out, id, Kind.ASSISTANT, block.path("text").asText(), null, null, false, meta);
            case "thinking", "redacted_thinking" -> {
                // Redacted thinking is saved as a signature over an empty body, and a streaming
                // block starts empty before its first delta: neither deserves a blank item. As in
                // HR's file reader, an unreadable block shows as a placeholder only under Show all.
                String thinking = block.path("thinking").asText("");
                if (!thinking.isBlank()) put(out, id, Kind.THINKING, thinking, null, null, false, meta);
                else if (showAll) put(out, id, Kind.THINKING, "(redacted thinking)", null, null, false, meta);
            }
            case "tool_use", "server_tool_use" -> {
                String tool = block.path("id").asText(id);
                toolModels.put(tool, models.message(message));
                put(out, "tool:" + tool, Kind.TOOL_USE,
                        block.has("_partialInput") ? block.path("_partialInput").asText() : block.path("input").toPrettyString(),
                        block.path("name").asText(), tool, false, meta);
            }
            default -> put(out, id, Kind.SYSTEM, block.toPrettyString(), null, null, false, meta);
        }
    }
    private static String contentText(JsonNode value) {
        if (value.isTextual()) return value.asText();
        if (value.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode block : value) parts.add(contentText(block));
            return String.join("\n", parts);
        }
        return switch (value.path("type").asText()) {
            case "text" -> value.path("text").asText();
            case "image" -> "[Image attachment]";
            case "document" -> "[Document attachment]";
            default -> value.toPrettyString();
        };
    }
    private void put(Map<String, TranscriptView.Update> out, String id, Kind kind, String text,
                     String tool, String toolId, boolean error, String meta) {
        out.put(id, new TranscriptView.Update(id, new Entry(kind, text, tool, toolId, error, meta), sequence));
    }
}
