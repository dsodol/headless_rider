package com.sodol.japp.subapps.codex_ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The list of Codex's own sessions on disk, backed by a persisted scan cache.
 *
 * <p>Summarising a rollout means reading its {@code session_meta} line, which embeds the base
 * prompt and every tool schema and so routinely runs past 200 KB. Doing that for every session
 * on every refresh would cost seconds; doing it on the SWT thread would freeze the frame. So
 * the result of {@link CodexTranscriptReader#scan} is cached to JSON and the walk only pays for
 * files it has not seen before.</p>
 *
 * <p>Caching on the file path alone is safe: rollouts are append-only and line 0 never changes
 * once written. The one thing that can change is the title — a session with no user message yet
 * has none — so an entry without a title is rescanned whenever the file has grown.</p>
 *
 * <p>Not thread-safe by design of its callers: every method is synchronized and the whole thing
 * is expected to be driven from one background worker at a time.</p>
 */
public class CodexRolloutIndex {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** A cached scan plus the file size it was taken at (for the missing-title retry). */
    private record CacheEntry(CodexTranscriptReader.RolloutInfo info, long size) {}

    private final Path cacheFile;
    private final Map<String, CacheEntry> cache = new HashMap<>();
    private boolean loaded;

    public CodexRolloutIndex(Path cacheFile) {
        this.cacheFile = cacheFile;
    }

    /**
     * Every readable rollout under {@code codexHome}, newest first. Slow on the first call for
     * a given Codex home (one pass per session); near-instant afterwards. Never throws.
     */
    public synchronized List<CodexTranscriptReader.RolloutInfo> list(Path codexHome) {
        if (!loaded) {
            load();
            loaded = true;
        }

        List<Path> files = CodexTranscriptReader.listRolloutFiles(codexHome);
        List<CodexTranscriptReader.RolloutInfo> out = new ArrayList<>();
        Map<String, CacheEntry> stillPresent = new HashMap<>();
        int scanned = 0;

        for (Path file : files) {
            String key = file.toString();
            long size = sizeOf(file);
            CacheEntry cached = cache.get(key);

            // Rescan when unseen, or when a title-less session has grown since we looked.
            if (cached == null || (cached.info().title() == null && cached.size() != size)) {
                CodexTranscriptReader.RolloutInfo info = CodexTranscriptReader.scan(file);
                scanned++;
                if (info == null) continue;   // unreadable / half-written: skip, don't cache
                cached = new CacheEntry(info, size);
            }

            stillPresent.put(key, cached);
            out.add(cached.info());
        }

        boolean changed = scanned > 0 || stillPresent.size() != cache.size();
        cache.clear();
        cache.putAll(stillPresent);
        if (changed) {
            save();
        }

        log.debug("Listed {} Codex rollouts ({} newly scanned)", out.size(), scanned);
        return out;
    }

    /** Forget everything cached, so the next {@link #list} rescans from scratch. */
    public synchronized void invalidate() {
        cache.clear();
        loaded = true;
        save();
    }

    private static long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (Exception e) {
            return -1;
        }
    }

    private void load() {
        if (!Files.isRegularFile(cacheFile)) return;
        try {
            JsonNode root = MAPPER.readTree(Files.readString(cacheFile, StandardCharsets.UTF_8));
            var fields = root.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                JsonNode n = field.getValue();
                String id = n.path("id").asText("");
                String cwd = n.path("cwd").asText("");
                if (id.isEmpty() || cwd.isEmpty()) continue;
                CodexTranscriptReader.RolloutInfo info = new CodexTranscriptReader.RolloutInfo(
                        Path.of(field.getKey()), id, cwd,
                        n.path("startedAt").asText(""), n.path("title").asText(null));
                cache.put(field.getKey(), new CacheEntry(info, n.path("size").asLong(-1)));
            }
            log.debug("Loaded {} cached rollout summaries from {}", cache.size(), cacheFile);
        } catch (Exception e) {
            log.warn("Failed to read rollout cache {}; rescanning from scratch", cacheFile, e);
            cache.clear();
        }
    }

    private void save() {
        try {
            Files.createDirectories(cacheFile.getParent());
            ObjectNode root = MAPPER.createObjectNode();
            for (Map.Entry<String, CacheEntry> e : cache.entrySet()) {
                CodexTranscriptReader.RolloutInfo info = e.getValue().info();
                ObjectNode n = root.putObject(e.getKey());
                n.put("id", info.sessionId());
                n.put("cwd", info.cwd());
                n.put("startedAt", info.startedAt());
                if (info.title() != null) n.put("title", info.title());
                n.put("size", e.getValue().size());
            }
            Files.writeString(cacheFile, MAPPER.writeValueAsString(root), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("Failed to write rollout cache {}", cacheFile, e);
        }
    }
}
