package com.sodol.japp.subapps.codex_ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.sodol.japp.subapps.codex_ui.CodexTranscriptReader.Discovered;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Follows prompt edits and forks made after a terminal was launched. Codex writes the
 * previous thread's id in the new rollout's session_meta.forked_from_id.
 *
 * <p>Only CLI children of the current thread in this working directory qualify. Historical
 * forks, unrelated sessions, and subagents cannot redirect the transcript. When two new
 * siblings exist, leave the choice unresolved instead of guessing from modification time.
 * All methods run on the session watch worker; no SWT or full transcript reads.</p>
 */
public final class CodexSessionFollower {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private record Fork(Discovered rollout, String parentId) {}

    private final Path codexHome;
    private final String cwd;
    private final Set<Path> seen;
    private final Map<String, Fork> forks = new HashMap<>();
    private final Set<String> ignoredIds = new HashSet<>();
    private final Set<String> reportedAmbiguities = new HashSet<>();

    /** Capture {@code before} immediately before spawning, including when resuming. */
    public CodexSessionFollower(Path codexHome, Set<Path> before, Path cwd) {
        this.codexHome = codexHome;
        this.cwd = cwd.toAbsolutePath().normalize().toString();
        this.seen = new HashSet<>(before);
    }

    /** Return the unique new direct child, or null until its metadata is readable. */
    public Discovered findFork(String currentSessionId) {
        if (currentSessionId == null || currentSessionId.isBlank()) return null;
        for (Path file : CodexTranscriptReader.snapshotRecent(codexHome)) {
            if (seen.contains(file)) continue;
            JsonNode meta = CodexTranscriptReader.readSessionMeta(file);
            if (meta == null) continue; // a partial first line must be retried next tick
            seen.add(file);

            String id = meta.path("id").asText("");
            String parent = meta.path("forked_from_id").asText("");
            if (id.isBlank() || parent.isBlank() || id.equals(parent)) continue;
            if (!file.getFileName().toString().endsWith("-" + id + ".jsonl")) continue;
            if (!"cli".equals(meta.path("source").asText(""))) continue;
            if (meta.hasNonNull("parent_thread_id")) continue; // an agent-owned thread
            if (!matchesCwd(meta.path("cwd").asText(""))) continue;
            // Keep only the small identity fields, not session_meta's large prompt/tool schemas.
            forks.put(id, new Fork(new Discovered(file, id), parent));
        }

        Discovered found = null;
        for (Fork fork : forks.values()) {
            Discovered candidate = fork.rollout();
            if (!currentSessionId.equals(fork.parentId())
                    || ignoredIds.contains(candidate.sessionId())
                    || !Files.isRegularFile(candidate.file())) continue;
            if (found != null) {
                if (reportedAmbiguities.add(currentSessionId)) {
                    log.warn("Multiple new Codex forks of {}; keeping the current transcript",
                            currentSessionId);
                }
                return null;
            }
            found = candidate;
        }
        return found;
    }

    /** Do not follow a thread already claimed by another live frame. */
    public void ignore(String sessionId) {
        ignoredIds.add(sessionId);
    }

    private boolean matchesCwd(String value) {
        if (value.isBlank()) return false;
        try {
            return cwd.equalsIgnoreCase(Path.of(value).toAbsolutePath().normalize().toString());
        } catch (InvalidPathException e) {
            log.debug("Ignoring Codex fork with invalid cwd: {}", value);
            return false;
        }
    }
}
