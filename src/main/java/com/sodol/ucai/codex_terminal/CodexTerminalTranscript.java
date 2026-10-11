package com.sodol.ucai.codex_terminal;

import com.fasterxml.jackson.databind.JsonNode;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Entry;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Kind;
import com.sodol.japp.subapps.headless_rider.TranscriptView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Display projection of the stored terminal transcript. The rows were produced by HR's rollout
 * parser and saved verbatim, so replaying them needs no second parser: each row is one entry.
 */
public final class CodexTerminalTranscript implements TranscriptView.IncrementalSource {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private final CodexTerminalStore store;
    private final UUID sessionId;
    private long cursor;

    public CodexTerminalTranscript(CodexTerminalStore store, UUID sessionId) {
        this.store = store;
        this.sessionId = sessionId;
    }

    @Override public String emptyNote() {
        return "No Codex conversation stored yet. Type in the Terminal tab to begin.";
    }

    @Override public TranscriptView.Batch read(long from, boolean showAll) throws Exception {
        if (from != cursor) {
            if (from != 0) throw new IllegalStateException("Reload the transcript to reset its cursor.");
            cursor = 0;
        }
        List<TranscriptView.Update> updates = new ArrayList<>();
        var events = store.events(sessionId, from, 1000);
        for (CodexTerminalStore.Event event : events) {
            Entry entry = entry(event.payload());
            // showAll keeps the quieter system lines that the parser marks as such.
            if (entry != null && (showAll || entry.kind() != Kind.SYSTEM))
                updates.add(new TranscriptView.Update("entry:" + event.sequence(), entry, event.sequence()));
            cursor = event.sequence();
        }
        if (!events.isEmpty())
            log.debug("Codex terminal transcript {}: read cursor {} -> {}, events={}, updates={}, showAll={}",
                    sessionId, from, cursor, events.size(), updates.size(), showAll);
        return new TranscriptView.Batch(updates, cursor);
    }

    /** Rebuilds the stored entry; an unreadable row becomes a visible note rather than a gap. */
    private static Entry entry(JsonNode payload) {
        String kind = payload.path("kind").asText("");
        if (kind.isEmpty()) return null;
        try {
            return new Entry(Kind.valueOf(kind), payload.path("text").asText(""),
                    text(payload, "toolName"), text(payload, "toolId"),
                    payload.path("isError").asBoolean(false), text(payload, "meta"));
        } catch (IllegalArgumentException error) {
            return new Entry(Kind.SYSTEM, "Unreadable transcript entry: " + payload, null, null, true, null);
        }
    }

    private static String text(JsonNode payload, String field) {
        JsonNode value = payload.path(field);
        return value.isNull() || value.isMissingNode() ? null : value.asText();
    }

    /** Stores an entry in the shape {@link #entry} reads back. */
    public static com.fasterxml.jackson.databind.node.ObjectNode payload(Entry entry) {
        var node = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        node.put("kind", entry.kind().name());
        node.put("text", entry.text() == null ? "" : entry.text());
        node.put("toolName", entry.toolName());
        node.put("toolId", entry.toolId());
        node.put("isError", entry.isError());
        node.put("meta", entry.meta());
        return node;
    }
}
