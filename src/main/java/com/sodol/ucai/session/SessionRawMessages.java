package com.sodol.ucai.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Entry;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Kind;
import com.sodol.japp.subapps.headless_rider.TranscriptView;
import com.sodol.ucai.claude.ClaudeStore;
import com.sodol.ucai.codex.CodexStore;
import com.sodol.ucai.project.ProjectStore;
import com.sodol.ucai.qwen.QwenStore;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Every persisted agent event, without projection, coalescing or hidden message types. */
public final class SessionRawMessages implements TranscriptView.IncrementalSource {
    private final ProjectStore projects;
    private final AgentType type;
    private final UUID sessionId;

    public SessionRawMessages(ProjectStore projects, AgentType type, UUID sessionId) {
        this.projects = projects;
        this.type = type;
        this.sessionId = sessionId;
    }

    @Override public TranscriptView.Batch read(long cursor, boolean pretty) throws Exception {
        List<TranscriptView.Update> updates = new ArrayList<>();
        long next = cursor;
        switch (type) {
            case CODEX -> {
                for (CodexStore.Event event : new CodexStore(projects).events(sessionId, cursor, 200)) {
                    updates.add(project(event.sequence(), event.time(), event.direction(), event.payload()));
                    next = event.sequence();
                }
            }
            case CLAUDE -> {
                for (ClaudeStore.Event event : new ClaudeStore(projects).events(sessionId, cursor, 200)) {
                    // The messages exchanged with Claude, and what the process did beside them.
                    if (!"local".equals(event.direction()) || processObservation(event.payload()))
                        updates.add(project(event.sequence(), event.time(), event.direction(), event.payload()));
                    next = event.sequence();
                }
            }
            case ANTHROPIC -> {
                for (com.sodol.ucai.anthropic.AnthropicStore.Event event
                        : new com.sodol.ucai.anthropic.AnthropicStore(projects).events(sessionId, cursor, 200)) {
                    updates.add(project(event.sequence(), event.time(), event.direction(), event.payload()));
                    next = event.sequence();
                }
            }
            case QWEN -> {
                for (QwenStore.Event event : new QwenStore(projects).events(sessionId, cursor, 200)) {
                    updates.add(project(event.sequence(), event.time(), event.direction(), event.payload()));
                    next = event.sequence();
                }
            }
        }
        return new TranscriptView.Batch(updates, next);
    }

    /**
     * A local note that belongs beside the messages: what the process did, as the launch with its
     * arguments, the pid it started with, stderr, a failed write, its exit. The pipe text (stdin,
     * stdout) is left out, being the messages themselves in journals written before they were
     * parsed, and UCAI's own notes - submission, model settings, errors - are the transcript's.
     */
    private static boolean processObservation(JsonNode payload) {
        if (!"ucai/raw".equals(payload.path("method").asText())) return false;
        String kind = payload.path("params").path("kind").asText();
        return !"stdin".equals(kind) && !"stdout".equals(kind);
    }

    @Override public String emptyNote() {
        if (type == AgentType.CLAUDE) return "No messages yet. Each message sent to or received from Claude Code appears here once, beside the launch, stderr and exit of the process itself.";
        if (type.isApi()) return "No session activity recorded yet. Each request, every streamed event and the saved messages, tool calls and results appear here when a message is sent.";
        return "No session activity recorded yet. Process launches, arguments, raw stdin/stdout, stderr and local events appear here when the agent starts.";
    }

    public static TranscriptView.Update project(long sequence, Instant time, String direction, JsonNode payload) {
        String label = "saved event (" + direction + ")";
        String meta = "#" + sequence + " · " + TranscriptMeta.time(time);
        String text = payload.toString();
        if ("ucai/raw".equals(payload.path("method").asText()) && payload.path("params").isObject()) {
            JsonNode trace = payload.path("params");
            label = trace.path("kind").asText("process");
            meta = "#" + sequence + " · " + TranscriptMeta.time(trace.path("time").asText(null), time)
                    + " · run " + trace.path("runId").asText() + " / " + trace.path("number").asLong();
            if (trace.has("text")) {
                text = trace.path("text").asText();
                // Preserve the remaining observation metadata as well as the exact stream text.
                com.fasterxml.jackson.databind.node.ObjectNode details = (com.fasterxml.jackson.databind.node.ObjectNode) trace.deepCopy();
                details.remove(List.of("text", "kind", "time", "runId", "number"));
                if (!details.isEmpty()) meta += " · " + details;
            } else text = trace.toString();
        }
        return new TranscriptView.Update("raw:" + sequence, new Entry(Kind.CHANNEL, text, label, null, false, meta), sequence);
    }
}
