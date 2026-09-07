package com.sodol.japp.subapps.codex_ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Entry;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Kind;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Tail;
import com.sodol.japp.subapps.headless_rider.TranscriptView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The Codex "participant" observer's own on-disk transcript, and the {@link TranscriptView.Source}
 * that renders it. We do NOT read Codex's app-server rollout (its id mapping is not guaranteed);
 * instead the {@link CodexParticipant} appends here as it feeds context and as the observer's
 * notifications arrive, so the panel shows exactly what we intend: fed context (collapsed), the
 * observer's reasoning and file reads, and its opinions.
 *
 * <p>Format is one JSON object per line — {@code {"k":kind,"t":text,"tn":tool,"ti":id,"e":err,"m":meta}}
 * — mapped straight onto {@link Entry}. Writes are whole-line + flush, so the tail reader never
 * sees a partial record. All methods are defensive: an I/O failure is logged and swallowed, never
 * propagated (the observer must never crash the host).</p>
 */
public class ParticipantTranscript implements TranscriptView.Source {

    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path file;
    private final Object writeLock = new Object();

    public ParticipantTranscript(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    /** Start a fresh transcript (truncate any previous one for this attach). Never throws. */
    public void reset() {
        synchronized (writeLock) {
            try {
                Files.createDirectories(file.getParent());
                Files.writeString(file, "", StandardCharsets.UTF_8);
            } catch (Exception e) {
                log.warn("could not reset participant transcript {}: {}", file, e.toString());
            }
        }
    }

    // ------------------------------------------------------------------ append API

    public void appendContext(String text) {
        // Fed CC events show as SYSTEM (collapsed, muted) so they don't crowd the observer's voice.
        append(Kind.SYSTEM, text, null, null, false, "fed to Codex");
    }

    public void appendReasoning(String text) {
        append(Kind.THINKING, text, null, null, false, null);
    }

    public void appendAgentMessage(String text) {
        append(Kind.ASSISTANT, text, null, null, false, null);
    }

    public void appendToolUse(String label, String input, String callId) {
        append(Kind.TOOL_USE, input, label, callId, false, null);
    }

    public void appendOpinion(String text, String summary) {
        String meta = summary == null || summary.isBlank() ? "opinion" : "opinion — " + summary;
        append(Kind.ASSISTANT, text, null, null, false, meta);
    }

    public void appendNote(String text) {
        append(Kind.SYSTEM, text, null, null, false, null);
    }

    private void append(Kind kind, String text, String toolName, String toolId, boolean err, String meta) {
        synchronized (writeLock) {
            try {
                ObjectNode o = MAPPER.createObjectNode();
                o.put("k", kind.name());
                o.put("t", text == null ? "" : text);
                if (toolName != null) o.put("tn", toolName);
                if (toolId != null) o.put("ti", toolId);
                if (err) o.put("e", true);
                if (meta != null) o.put("m", meta);
                Files.writeString(file, MAPPER.writeValueAsString(o) + "\n",
                        StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.APPEND);
            } catch (Exception e) {
                log.warn("participant transcript append failed: {}", e.toString());
            }
        }
    }

    // ------------------------------------------------------------------ Source

    @Override
    public Path locate() {
        return Files.exists(file) ? file : null;
    }

    @Override
    public Tail parseFrom(Path f, long fromOffset, boolean showAll) throws IOException {
        byte[] all = Files.readAllBytes(f);
        int len = all.length;
        int start = (fromOffset < 0 || fromOffset > len) ? 0 : (int) fromOffset; // rotation-safe
        int lastNl = -1;
        for (int i = len - 1; i >= start; i--) {
            if (all[i] == '\n') { lastNl = i; break; }
        }
        if (lastNl < 0) {
            return new Tail(List.of(), start); // no complete new line yet
        }
        String chunk = new String(all, start, (lastNl + 1) - start, StandardCharsets.UTF_8);
        List<Entry> entries = new ArrayList<>();
        for (String line : chunk.split("\n")) {
            if (line.isBlank()) continue;
            Entry e = toEntry(line, showAll);
            if (e != null) entries.add(e);
        }
        return new Tail(entries, lastNl + 1);
    }

    @Override
    public String notFoundNote() {
        return "Codex participant not attached yet. Use Attach to start the observer.";
    }

    private Entry toEntry(String line, boolean showAll) {
        try {
            JsonNode o = MAPPER.readTree(line);
            Kind kind = parseKind(o.path("k").asText("SYSTEM"));
            if (!showAll && (kind == Kind.TOOL_USE || kind == Kind.THINKING)) {
                // "Show all" off: still show these, but this hook mirrors the CC view's semantics
                // if we later choose to hide verbose lines. For now we keep them.
            }
            String text = o.path("t").asText("");
            String tn = o.path("tn").asText(null);
            String ti = o.path("ti").asText(null);
            boolean err = o.path("e").asBoolean(false);
            String meta = o.path("m").asText(null);
            return new Entry(kind, text, tn, ti, err, meta);
        } catch (Exception e) {
            return new Entry(Kind.SYSTEM, "[unparseable transcript line]", null, null, false, null);
        }
    }

    private static Kind parseKind(String s) {
        try {
            return Kind.valueOf(s);
        } catch (Exception e) {
            return Kind.SYSTEM;
        }
    }

    // Kept to document the record we depend on; harmless.
    @SuppressWarnings("unused")
    private static final Class<?> READER = CcTranscriptReader.class;
}
