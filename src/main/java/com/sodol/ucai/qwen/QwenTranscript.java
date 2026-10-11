package com.sodol.ucai.qwen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Entry;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Kind;
import com.sodol.japp.subapps.headless_rider.TranscriptView;
import com.sodol.ucai.session.TranscriptMeta;
import com.sodol.ucai.session.ModelState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Projects saved Qwen events into HR's shared transcript. Streaming chunks and the
 * authoritative saved message use the same display ids, so a reply is shown once.
 */
public final class QwenTranscript implements TranscriptView.IncrementalSource {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();
    private final QwenStore store;
    private final UUID sessionId;
    /** Streaming state per "turn:round" until its saved message arrives. */
    private final Map<String, Stream> streams = new LinkedHashMap<>();
    private final QwenModelState models = new QwenModelState();
    private final Map<String, Entry> submissions = new LinkedHashMap<>();
    /** Submission time per turn, for the "took" footer of each reply. */
    private final Map<String, java.time.Instant> turnStarts = new LinkedHashMap<>();
    private long cursor;
    private boolean all;
    /** Set from the UI thread while a read runs on the projection's worker. */
    private volatile boolean streaming = true;

    @Override public void setStreaming(boolean streaming) { this.streaming = streaming; }

    private static final class Stream {
        final StringBuilder content = new StringBuilder();
        final StringBuilder reasoning = new StringBuilder();
        final Map<Integer, String> callIds = new LinkedHashMap<>();
        final Map<Integer, String> names = new LinkedHashMap<>();
        final Map<Integer, StringBuilder> arguments = new LinkedHashMap<>();
        boolean finished;
    }

    public QwenTranscript(QwenStore store, UUID sessionId) { this.store = store; this.sessionId = sessionId; }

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
        for (QwenStore.Event event : store.events(sessionId, from, 1000)) {
            try { project(event, showAll, updates); }
            catch (RuntimeException error) {
                log.warn("Qwen transcript {}: projection failed at event {}", sessionId, event.sequence(), error);
                put(updates, "error:" + event.sequence(), Kind.SYSTEM,
                        "Could not display Qwen event " + event.sequence() + ": " + error.getMessage(), null, null, true, TranscriptMeta.time(event.time()));
            }
            cursor = event.sequence();
        }
        return new TranscriptView.Batch(new ArrayList<>(updates.values()), cursor);
    }

    public void project(QwenStore.Event event, boolean showAll, Map<String, TranscriptView.Update> out) {
        JsonNode value = event.payload();
        JsonNode params = value.path("params");
        ModelState state = models.observe(value);
        String time = TranscriptMeta.time(event.time());
        String meta = time + state.footer();
        String key = "event:" + event.sequence();
        switch (value.path("method").asText()) {
            case "ucai/raw", "qwen/toolStart", "qwen/toolApprovalResponse" -> { /* Raw tab and the tool result cover these. */ }
            case "ucai/submission" -> {
                turnStarts.put(params.path("id").asText(), event.time());
                StringBuilder text = new StringBuilder(params.path("text").asText());
                for (JsonNode file : params.path("files"))
                    text.append(text.isEmpty() ? "" : "\n").append("[Attachment] ").append(file.asText());
                String turn = params.path("id").asText(key);
                submissions.put(turn, new Entry(Kind.USER, text.toString(), null, null, false, time));
                put(out, "user:" + turn, Kind.USER, text.toString(), null, null, false, meta);
            }
            case "qwen/request" -> {
                String turn = params.path("turn").asText();
                Entry user = submissions.get(turn);
                if (user != null && params.path("round").asInt() == 1)
                    put(out, "user:" + turn, Kind.USER, user.text(), null, null, false, user.meta() + state.footer());
            }
            case "qwen/chunk" -> chunk(params, meta, out);
            case "qwen/message" -> {
                java.time.Instant start = turnStarts.get(params.path("turn").asText());
                message(params, meta, meta + TranscriptMeta.took(start == null ? -1 : java.time.Duration.between(start, event.time()).toMillis())
                        + TranscriptMeta.context(params.path("usage").path("prompt_tokens").asLong(0), params.path("contextWindow").asLong(0)), out);
            }
            case "qwen/toolResult" -> {
                String callId = params.path("callId").asText();
                put(out, "tool:" + callId + ":result", Kind.TOOL_RESULT, params.path("message").path("content").asText(),
                        params.path("name").asText(), callId, !params.path("success").asBoolean(), meta);
            }
            case "qwen/toolApproval" -> put(out, key, Kind.SYSTEM, "Approval requested for " + params.path("params").path("tool").asText()
                    + "\n" + params.path("params").path("arguments").toPrettyString(), null, null, false, meta);
            case "qwen/turnCompleted" -> {
                String status = params.path("status").asText();
                if ("interrupted".equals(status)) put(out, key, Kind.SYSTEM, "Interrupted by you.", null, null, false, meta);
                else if (!"completed".equals(status)) put(out, key, Kind.SYSTEM, ("limit".equals(status) ? "" : "Qwen turn failed: ")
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

    private void chunk(JsonNode params, String meta, Map<String, TranscriptView.Update> out) {
        String id = params.path("turn").asText() + ":" + params.path("round").asInt();
        Stream stream = streams.get(id);
        if (stream == null) { stream = new Stream(); streams.put(id, stream); }
        if (stream.finished) return;
        JsonNode chunk = params.path("chunk");
        for (JsonNode choice : chunk.path("choices")) {
            JsonNode delta = choice.path("delta");
            if (delta.path("reasoning_content").isTextual() && !delta.path("reasoning_content").asText().isEmpty()) {
                stream.reasoning.append(delta.path("reasoning_content").asText());
            }
            if (delta.path("content").isTextual() && !delta.path("content").asText().isEmpty()) {
                stream.content.append(delta.path("content").asText());
            }
            for (JsonNode part : delta.path("tool_calls")) {
                int index = part.path("index").asInt(stream.callIds.size());
                if (part.path("id").isTextual() && !part.path("id").asText().isEmpty()) stream.callIds.put(index, part.path("id").asText());
                if (part.path("function").path("name").isTextual() && !part.path("function").path("name").asText().isEmpty())
                    stream.names.put(index, part.path("function").path("name").asText());
                if (!stream.arguments.containsKey(index)) stream.arguments.put(index, new StringBuilder());
                stream.arguments.get(index).append(part.path("function").path("arguments").asText());
            }
        }
        // The chunks keep accumulating either way; with streaming off, the saved message draws them once.
        if (!streaming) return;
        if (!stream.reasoning.isEmpty())
            put(out, "qwen:" + id + ":thinking", Kind.THINKING, stream.reasoning.toString(), null, null, false, meta);
        if (!stream.content.isEmpty())
            put(out, "qwen:" + id + ":text", Kind.ASSISTANT, stream.content.toString(), null, null, false, meta);
        for (var call : stream.callIds.entrySet()) {
            int index = call.getKey();
            String callId = call.getValue();
            put(out, "tool:" + callId, Kind.TOOL_USE, stream.arguments.get(index).toString(),
                    stream.names.get(index), callId, false, meta);
        }
    }

    /** replyMeta ("took" and context) goes on the reply text, or on its first tool call when there is no text. */
    private void message(JsonNode params, String meta, String replyMeta, Map<String, TranscriptView.Update> out) {
        String id = params.path("turn").asText() + ":" + params.path("round").asInt();
        Stream stream = streams.get(id);
        if (stream == null) { stream = new Stream(); streams.put(id, stream); }
        stream.finished = true;
        String reasoning = params.path("reasoning").asText();
        if (!reasoning.isEmpty()) put(out, "qwen:" + id + ":thinking", Kind.THINKING, reasoning, null, null, false, meta);
        JsonNode message = params.path("message");
        String content = message.path("content").asText();
        if (!content.isEmpty()) put(out, "qwen:" + id + ":text", Kind.ASSISTANT, content, null, null, false, replyMeta);
        boolean first = content.isEmpty();
        for (JsonNode call : message.path("tool_calls")) {
            String callId = call.path("id").asText();
            String arguments = call.path("function").path("arguments").asText();
            try {
                JsonNode parsed = JSON.readTree(arguments);
                if (parsed != null && parsed.isObject()) arguments = parsed.toPrettyString();
            } catch (Exception invalid) { /* Show the model's text as sent. */ }
            put(out, "tool:" + callId, Kind.TOOL_USE, arguments, call.path("function").path("name").asText(), callId, false,
                    first ? replyMeta : meta);
            first = false;
        }
        if ("interrupted".equals(params.path("finishReason").asText()) && !content.isEmpty())
            put(out, "qwen:" + id + ":stopped", Kind.SYSTEM, "Reply stopped before completion.", null, null, false, meta);
        if ("length".equals(params.path("finishReason").asText()))
            put(out, "qwen:" + id + ":length", Kind.SYSTEM, "Reply reached the output token limit.", null, null, true, meta);
    }

    private static void put(Map<String, TranscriptView.Update> out, String id, Kind kind, String text,
                            String tool, String toolId, boolean error, String meta) {
        out.put(id, new TranscriptView.Update(id, new Entry(kind, text, tool, toolId, error, meta)));
    }
}
