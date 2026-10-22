package com.sodol.ucai.anthropic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Entry;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Kind;
import com.sodol.japp.subapps.headless_rider.TranscriptView;
import com.sodol.ucai.session.ModelState;
import com.sodol.ucai.session.TranscriptMeta;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Projects saved Anthropic events into HR's shared transcript. Streaming events and the
 * authoritative saved message use the same display ids, so a reply is shown once.
 */
public final class AnthropicTranscript implements TranscriptView.IncrementalSource {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private final AnthropicStore store;
    private final UUID sessionId;
    /** Streaming state per "turn:round" until its saved message arrives. */
    private final Map<String, Stream> streams = new LinkedHashMap<>();
    private final AnthropicModelState models = new AnthropicModelState();
    private final Map<String, Entry> submissions = new LinkedHashMap<>();
    /** Submission time per turn, for the "took" footer of each reply. */
    private final Map<String, java.time.Instant> turnStarts = new LinkedHashMap<>();
    private long cursor;
    private boolean all;
    /** Event being projected, stamped on everything it produces so items can locate their raw. */
    private long sequence;

    private static final class Stream {
        final Map<Integer, ObjectNode> blocks = new LinkedHashMap<>();
        boolean finished;
    }

    public AnthropicTranscript(AnthropicStore store, UUID sessionId) { this.store = store; this.sessionId = sessionId; }

    @Override public TranscriptView.Batch read(long from, boolean showAll) throws Exception {
        if (from != cursor || all != showAll) {
            streams.clear();
            models.clear();
            submissions.clear();
            turnStarts.clear();
            cursor = 0;
            all = showAll;
            if (from != 0) throw new IllegalStateException("Reload the transcript to reset its cursor.");
        }
        Map<String, TranscriptView.Update> updates = new LinkedHashMap<>();
        for (AnthropicStore.Event event : store.events(sessionId, from, 1000)) {
            try { project(event, showAll, updates); }
            catch (RuntimeException error) {
                log.warn("Anthropic transcript {}: projection failed at event {}", sessionId, event.sequence(), error);
                put(updates, "error:" + event.sequence(), Kind.SYSTEM,
                        "Could not display Anthropic event " + event.sequence() + ": " + error.getMessage(), null, null, true, TranscriptMeta.time(event.time()));
            }
            cursor = event.sequence();
        }
        return new TranscriptView.Batch(new ArrayList<>(updates.values()), cursor);
    }

    public void project(AnthropicStore.Event event, boolean showAll, Map<String, TranscriptView.Update> out) {
        sequence = event.sequence();
        JsonNode value = event.payload();
        JsonNode params = value.path("params");
        ModelState state = models.observe(value);
        String time = TranscriptMeta.time(event.time());
        String meta = time + state.footer();
        String key = "event:" + event.sequence();
        switch (value.path("method").asText()) {
            case "ucai/raw", "anthropic/toolStart", "anthropic/toolApprovalResponse" -> { /* Raw tab and the tool result cover these. */ }
            case "ucai/submission" -> {
                turnStarts.put(params.path("id").asText(), event.time());
                StringBuilder text = new StringBuilder(params.path("text").asText());
                for (JsonNode file : params.path("files"))
                    text.append(text.isEmpty() ? "" : "\n").append("[Attachment] ").append(file.asText());
                String turn = params.path("id").asText(key);
                submissions.put(turn, new Entry(Kind.USER, text.toString(), null, null, false, time));
                put(out, "user:" + turn, Kind.USER, text.toString(), null, null, false, meta);
            }
            case "anthropic/request" -> {
                String turn = params.path("turn").asText();
                Entry user = submissions.get(turn);
                if (user != null && params.path("round").asInt() == 1)
                    put(out, "user:" + turn, Kind.USER, user.text(), null, null, false, user.meta() + state.footer());
            }
            case "anthropic/event" -> stream(params, meta, showAll, out);
            case "anthropic/message" -> {
                java.time.Instant start = turnStarts.get(params.path("turn").asText());
                JsonNode usage = params.path("usage");
                long tokens = usage.path("input_tokens").asLong(0) + usage.path("cache_creation_input_tokens").asLong(0)
                        + usage.path("cache_read_input_tokens").asLong(0);
                message(params, meta, meta + TranscriptMeta.took(start == null ? -1 : java.time.Duration.between(start, event.time()).toMillis())
                        + TranscriptMeta.context(tokens, params.path("contextWindow").asLong(0)), showAll, out);
            }
            case "anthropic/toolResult" -> {
                String callId = params.path("callId").asText();
                put(out, "tool:" + callId + ":result", Kind.TOOL_RESULT, resultText(params.path("block").path("content")),
                        params.path("name").asText(), callId, !params.path("success").asBoolean(), meta);
            }
            case "anthropic/toolApproval" -> put(out, key, Kind.SYSTEM, "Approval requested for " + params.path("params").path("tool").asText()
                    + "\n" + params.path("params").path("arguments").toPrettyString(), null, null, false, meta);
            case "anthropic/turnCompleted" -> {
                String status = params.path("status").asText();
                if ("interrupted".equals(status)) put(out, key, Kind.SYSTEM, "Interrupted by you.", null, null, false, meta);
                else if (!"completed".equals(status)) put(out, key, Kind.SYSTEM, ("limit".equals(status) ? "" : "Claude API turn failed: ")
                        + params.path("error").asText(), null, null, true, meta);
                else if (showAll) put(out, key, Kind.SYSTEM, value.toPrettyString(), null, null, false, meta);
            }
            case "ucai/submissionFailed" -> put(out, key, Kind.SYSTEM, "Submission was not confirmed.\n"
                    + params.path("message").asText(), null, null, true, meta);
            case "ucai/interrupted" -> put(out, key, Kind.SYSTEM, "Interrupted by you.", null, null, false, meta);
            case "ucai/error" -> put(out, key, Kind.SYSTEM, params.path("message").asText(), null, null, true, meta);
            default -> { if (showAll) put(out, key, Kind.SYSTEM, value.toPrettyString(), null, null, false, meta); }
        }
    }

    /** Applies one streamed event to the round's blocks and redraws the block it touched. */
    private void stream(JsonNode params, String meta, boolean showAll, Map<String, TranscriptView.Update> out) {
        String id = params.path("turn").asText() + ":" + params.path("round").asInt();
        Stream stream = streams.get(id);
        if (stream == null) { stream = new Stream(); streams.put(id, stream); }
        if (stream.finished) return;
        JsonNode data = params.path("data");
        String type = data.path("type").asText();
        int index = data.path("index").asInt(-1);
        if (!List.of("content_block_start", "content_block_delta", "content_block_stop").contains(type) || index < 0 || index > 10000) return;
        if ("content_block_start".equals(type) && data.path("content_block").isObject())
            stream.blocks.put(index, (ObjectNode) data.path("content_block").deepCopy());
        ObjectNode block = stream.blocks.get(index);
        if (block == null) return;
        if ("content_block_delta".equals(type)) {
            JsonNode delta = data.path("delta");
            switch (delta.path("type").asText()) {
                case "text_delta" -> block.put("text", block.path("text").asText() + delta.path("text").asText());
                case "thinking_delta" -> block.put("thinking", block.path("thinking").asText() + delta.path("thinking").asText());
                case "input_json_delta" -> block.put("_partialInput", block.path("_partialInput").asText() + delta.path("partial_json").asText());
                default -> { }
            }
        }
        render(id, index, block, meta, meta, showAll, out);
    }

    /** replyMeta ("took" and context) goes on the first text block, or on the first tool call when there is no text. */
    private void message(JsonNode params, String meta, String replyMeta, boolean showAll, Map<String, TranscriptView.Update> out) {
        String id = params.path("turn").asText() + ":" + params.path("round").asInt();
        Stream stream = streams.get(id);
        if (stream == null) { stream = new Stream(); streams.put(id, stream); }
        stream.finished = true;
        boolean first = true;
        int index = 0;
        for (JsonNode block : params.path("message").path("content")) {
            String type = block.path("type").asText();
            boolean carries = "text".equals(type) || "tool_use".equals(type);
            render(id, index++, block, meta, first && carries ? replyMeta : meta, showAll, out);
            if (carries) first = false;
        }
        String stop = params.path("stopReason").asText();
        if (params.path("interrupted").asBoolean()) put(out, "anthropic:" + id + ":stopped", Kind.SYSTEM, "Reply stopped before completion.", null, null, false, meta);
        else if ("max_tokens".equals(stop)) put(out, "anthropic:" + id + ":stop", Kind.SYSTEM, "Reply reached the output token limit.", null, null, true, meta);
        else if ("refusal".equals(stop)) put(out, "anthropic:" + id + ":stop", Kind.SYSTEM, "Claude declined to continue this reply (refusal).", null, null, true, meta);
        else if ("model_context_window_exceeded".equals(stop)) put(out, "anthropic:" + id + ":stop", Kind.SYSTEM, "Reply stopped at the context window limit.", null, null, true, meta);
    }

    private void render(String round, int index, JsonNode block, String meta, String replyMeta, boolean showAll,
                        Map<String, TranscriptView.Update> out) {
        String id = "anthropic:" + round + ":" + index;
        switch (block.path("type").asText()) {
            case "text" -> {
                if (!block.path("text").asText().isEmpty()) put(out, id, Kind.ASSISTANT, block.path("text").asText(), null, null, false, replyMeta);
            }
            case "thinking", "redacted_thinking" -> {
                // Omitted display and redacted thinking leave an empty body; a streaming block starts
                // empty before its first delta. None deserves a blank item; Show all names the placeholder.
                String thinking = block.path("thinking").asText("");
                if (!thinking.isBlank()) put(out, id, Kind.THINKING, thinking, null, null, false, meta);
                else if (showAll) put(out, id, Kind.THINKING, "(thinking not shown)", null, null, false, meta);
            }
            case "tool_use" -> {
                String tool = block.path("id").asText(id);
                put(out, "tool:" + tool, Kind.TOOL_USE,
                        block.has("_partialInput") ? block.path("_partialInput").asText() : block.path("input").toPrettyString(),
                        block.path("name").asText(), tool, false, replyMeta);
            }
            default -> { if (showAll) put(out, id, Kind.SYSTEM, block.toPrettyString(), null, null, false, meta); }
        }
    }

    /** A tool result's content is a string or text blocks. */
    public static String resultText(JsonNode content) {
        if (content.isMissingNode() || content.isNull()) return "";
        if (content.isTextual()) return content.asText();
        List<String> parts = new ArrayList<>();
        for (JsonNode block : content) parts.add(block.path("text").isTextual() ? block.path("text").asText() : block.toPrettyString());
        return String.join("\n", parts);
    }

    private void put(Map<String, TranscriptView.Update> out, String id, Kind kind, String text,
                     String tool, String toolId, boolean error, String meta) {
        out.put(id, new TranscriptView.Update(id, new Entry(kind, text, tool, toolId, error, meta), sequence));
    }
}
