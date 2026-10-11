package com.sodol.ucai.claude;

import com.sodol.japp.subapps.headless_rider.CcTranscriptReader;
import com.sodol.japp.subapps.headless_rider.TranscriptView;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Adapts saved complete Claude messages to HR's file-tail observer interface. */
public final class ClaudeObserverSource implements TranscriptView.Source {
    private final ClaudeStore store;
    private final UUID sessionId;
    private ClaudeTranscript projection;
    private final Map<String, CcTranscriptReader.Entry> delivered = new LinkedHashMap<>();

    public ClaudeObserverSource(ClaudeStore store, UUID sessionId) {
        this.store = store;
        this.sessionId = sessionId;
        projection = new ClaudeTranscript(store, sessionId);
    }

    /** An opaque source identity; parseFrom reads PostgreSQL rather than this path. */
    @Override public Path locate() { return Path.of(sessionId.toString()); }

    @Override public CcTranscriptReader.Tail parseFrom(Path ignored, long from, boolean showAll) throws IOException {
        try {
            if (from == 0) {
                delivered.clear();
                projection = new ClaudeTranscript(store, sessionId);
            }
            Map<String, TranscriptView.Update> updates = new LinkedHashMap<>();
            long cursor = from;
            for (ClaudeStore.Event event : store.events(sessionId, from, 1000)) {
                cursor = event.sequence();
                // The observer receives complete messages, rather than each streamed fragment.
                if (!"stream_event".equals(event.payload().path("type").asText()))
                    projection.project(event, false, updates);
            }
            var entries = new ArrayList<CcTranscriptReader.Entry>();
            for (TranscriptView.Update update : updates.values()) {
                CcTranscriptReader.Entry entry = update.entry();
                // Mirrored/replayed messages may have a different transport timestamp.
                CcTranscriptReader.Entry identity = new CcTranscriptReader.Entry(entry.kind(), entry.text(),
                        entry.toolName(), entry.toolId(), entry.isError(), null);
                if (identity.equals(delivered.put(update.id(), identity))) continue;
                entries.add(entry);
            }
            return new CcTranscriptReader.Tail(entries, cursor);
        } catch (Exception error) { throw new IOException("Could not read UCAI conversation for the Codex observer.", error); }
    }
}
