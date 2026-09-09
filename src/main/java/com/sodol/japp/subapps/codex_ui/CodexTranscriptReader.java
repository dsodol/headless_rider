package com.sodol.japp.subapps.codex_ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Entry;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Kind;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Tail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Mines Codex's own on-disk session transcript ("rollout") and parses it into the same
 * displayable {@link Entry} records the Claude Code reader produces, so the shared
 * TranscriptView and Markdown exporter render both agents identically.
 *
 * <p>Codex persists every session as an append-only JSON Lines file at
 * {@code <CODEX_HOME>/sessions/YYYY/MM/DD/rollout-<local-timestamp>-<session-id>.jsonl}
 * ({@code CODEX_HOME} defaults to {@code %USERPROFILE%/.codex}). Every line is an envelope
 * {@code {timestamp, type, payload}}. The types that matter:</p>
 * <ul>
 *   <li>{@code session_meta}: first line; {@code payload.id} is the session id (the file name's
 *       suffix), {@code payload.cwd} the working directory. Also embeds the full base prompt
 *       and every tool schema, so it can run past 200 KB.</li>
 *   <li>{@code response_item}: the model-facing record. {@code payload.type} is {@code message}
 *       (role user/assistant/developer, content parts {@code input_text}/{@code output_text}),
 *       {@code reasoning} (summary parts; body is encrypted), {@code function_call}
 *       (name, arguments, call_id) and {@code function_call_output} (call_id, output).</li>
 *   <li>{@code event_msg}: UI-facing echoes of the above ({@code user_message},
 *       {@code agent_message}, {@code agent_reasoning}) which are skipped as duplicates, plus
 *       {@code token_count}, the only record that carries the real model context window.</li>
 *   <li>{@code turn_context}: per-turn cwd / approval / sandbox policy (shown with "Show all").</li>
 * </ul>
 *
 * <p>Injected context (environment, AGENTS.md instructions, plugin lists) arrives as
 * {@code role:user} messages wrapped in a tag such as {@code <environment_context>}; those are
 * demoted to {@link Kind#SYSTEM} so they never render as the human's words.</p>
 *
 * <p>Unlike Claude Code, Codex does not accept a caller-chosen session id: the id is learned
 * after launch by watching the sessions folder for the new rollout (see
 * {@link #snapshotRecent} / {@link #findNew}). Stateless: the read cursor lives with the caller.</p>
 */
public final class CodexTranscriptReader {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final DateTimeFormatter DATETIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String ROLLOUT_PREFIX = "rollout-";
    private static final String ROLLOUT_SUFFIX = ".jsonl";

    private CodexTranscriptReader() {}

    /** A newly-discovered rollout: the file and the session id Codex assigned. */
    public record Discovered(Path file, String sessionId) {}

    /**
     * A rollout on disk, summarised for the sessions list: what Codex calls it, where it ran,
     * when it started, and a title lifted from its first user message ({@code null} when the
     * session never got one).
     */
    public record RolloutInfo(Path file, String sessionId, String cwd, String startedAt, String title) {}

    // =========================================================================
    // Location
    // =========================================================================

    /** {@code <CODEX_HOME>/sessions}; {@code codexHome} null means the default {@code ~/.codex}. */
    public static Path sessionsRoot(Path codexHome) {
        Path home = codexHome != null ? codexHome : Path.of(System.getProperty("user.home"), ".codex");
        return home.resolve("sessions");
    }

    /**
     * Locate the rollout for {@code sessionId}: the file named {@code rollout-*-<id>.jsonl}
     * anywhere under the date-sharded sessions tree. Newest date folders are searched first.
     * Returns null if not found (or the tree does not exist yet).
     */
    public static Path locate(Path codexHome, String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return null;
        Path root = sessionsRoot(codexHome);
        if (!Files.isDirectory(root)) return null;
        String suffix = "-" + sessionId + ROLLOUT_SUFFIX;
        try (Stream<Path> walk = Files.walk(root, 4)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(suffix))
                    .max(Comparator.comparing(Path::toString))
                    .orElse(null);
        } catch (IOException e) {
            log.warn("Failed to scan {} for session {}", root, sessionId, e);
            return null;
        }
    }

    /**
     * Snapshot the rollout files in today's and yesterday's date folders (yesterday covers a
     * launch around midnight). Take it right before spawning {@code codex}; pass it to
     * {@link #findNew} to tell the new session's file from the pre-existing ones.
     */
    public static Set<Path> snapshotRecent(Path codexHome) {
        Set<Path> out = new HashSet<>();
        for (Path dir : recentDayDirs(codexHome)) {
            try (Stream<Path> files = Files.list(dir)) {
                files.filter(CodexTranscriptReader::isRollout).forEach(out::add);
            } catch (IOException e) {
                log.warn("Failed to list {}", dir, e);
            }
        }
        return out;
    }

    /**
     * Find a rollout that did not exist in {@code before} and whose {@code session_meta.cwd}
     * matches {@code cwd}. Newest first, so two frames launched seconds apart in the same
     * directory each claim their own file (callers exclude files already claimed). Returns
     * null while nothing new has appeared.
     */
    public static Discovered findNew(Path codexHome, Set<Path> before, Path cwd) {
        List<Path> candidates = new ArrayList<>();
        for (Path dir : recentDayDirs(codexHome)) {
            try (Stream<Path> files = Files.list(dir)) {
                files.filter(CodexTranscriptReader::isRollout)
                        .filter(p -> !before.contains(p))
                        .forEach(candidates::add);
            } catch (IOException e) {
                log.warn("Failed to list {}", dir, e);
            }
        }
        candidates.sort(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed());

        String wanted = normalizeDir(cwd);
        for (Path file : candidates) {
            JsonNode meta = readSessionMeta(file);
            if (meta == null) continue;
            String metaCwd = normalizeDir(Path.of(meta.path("cwd").asText("")));
            if (!wanted.equalsIgnoreCase(metaCwd)) continue;
            String id = meta.path("id").asText(null);
            if (id == null || id.isEmpty()) continue;
            return new Discovered(file, id);
        }
        return null;
    }

    /** Today's and yesterday's {@code YYYY/MM/DD} folders that exist, newest first. */
    private static List<Path> recentDayDirs(Path codexHome) {
        Path root = sessionsRoot(codexHome);
        List<Path> dirs = new ArrayList<>();
        LocalDate today = LocalDate.now();
        for (LocalDate d : new LocalDate[]{today, today.minusDays(1)}) {
            Path dir = root.resolve(String.format("%04d", d.getYear()))
                    .resolve(String.format("%02d", d.getMonthValue()))
                    .resolve(String.format("%02d", d.getDayOfMonth()));
            if (Files.isDirectory(dir)) dirs.add(dir);
        }
        return dirs;
    }

    private static boolean isRollout(Path p) {
        String n = p.getFileName().toString();
        return Files.isRegularFile(p) && n.startsWith(ROLLOUT_PREFIX) && n.endsWith(ROLLOUT_SUFFIX);
    }

    private static String normalizeDir(Path p) {
        try {
            return p.toAbsolutePath().normalize().toString();
        } catch (Exception e) {
            return p.toString();
        }
    }

    /**
     * Read just the first line and return its {@code session_meta} payload, or null. Uses a
     * bounded line read (never the whole file): the live TUI is appending and line 0 alone
     * can be hundreds of KB.
     */
    static JsonNode readSessionMeta(Path file) {
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line = r.readLine();
            if (line == null || line.isBlank()) return null;
            JsonNode node = mapper.readTree(line);
            if (!"session_meta".equals(node.path("type").asText(""))) return null;
            return node.path("payload");
        } catch (Exception e) {
            log.debug("Not a readable rollout (yet): {} ({})", file, e.toString());
            return null;
        }
    }

    // =========================================================================
    // Listing (every rollout, not just this app's own)
    // =========================================================================

    // How far past line 0 to look for the first user message before giving up on a title.
    private static final int TITLE_SCAN_LINES = 200;
    private static final int TITLE_MAX_CHARS = 70;
    private static final java.util.regex.Pattern UUID_TAIL = java.util.regex.Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final java.util.regex.Pattern NAME_STAMP =
            java.util.regex.Pattern.compile("^(\\d{4}-\\d{2}-\\d{2})T(\\d{2})-(\\d{2})-(\\d{2})$");

    /**
     * Every rollout file under the sessions tree, newest first. Unlike {@link #snapshotRecent}
     * this walks all date folders, so it is the expensive one — the caller is expected to run
     * it off the UI thread.
     */
    public static List<Path> listRolloutFiles(Path codexHome) {
        Path root = sessionsRoot(codexHome);
        if (!Files.isDirectory(root)) return List.of();
        try (Stream<Path> walk = Files.walk(root, 4)) {
            List<Path> files = new ArrayList<>(walk.filter(CodexTranscriptReader::isRollout).toList());
            files.sort(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed());
            return files;
        } catch (IOException e) {
            log.warn("Failed to list rollouts under {}", root, e);
            return List.of();
        }
    }

    /**
     * Summarise one rollout in a single pass: id and cwd from {@code session_meta} (line 0),
     * start time from the file name, title from the first genuine user message. Stops at that
     * message or after {@link #TITLE_SCAN_LINES} lines. Line 0 alone can be hundreds of KB, so
     * callers should cache the result rather than rescan (see {@link CodexRolloutIndex}).
     *
     * @return null when the file has no readable {@code session_meta} — a half-written rollout
     *         or something that merely looks like one.
     */
    public static RolloutInfo scan(Path file) {
        String name = file.getFileName().toString();
        String id = sessionIdFromName(name);
        String startedAt = startedAtFromName(name);
        String cwd = null;
        String title = null;

        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String first = r.readLine();
            if (first == null || first.isBlank()) return null;
            JsonNode head = mapper.readTree(first);
            if (!"session_meta".equals(head.path("type").asText(""))) return null;
            JsonNode meta = head.path("payload");
            cwd = meta.path("cwd").asText("");
            String metaId = meta.path("id").asText(null);
            if (metaId != null && !metaId.isEmpty()) id = metaId;

            String line;
            int scanned = 0;
            while (title == null && scanned++ < TITLE_SCAN_LINES && (line = r.readLine()) != null) {
                JsonNode node = tryParse(line);
                if (node == null) continue;
                if (!"response_item".equals(node.path("type").asText(""))) continue;
                JsonNode p = node.path("payload");
                if (!"message".equals(p.path("type").asText(""))) continue;
                if (!"user".equals(p.path("role").asText(""))) continue;
                String text = textOf(p.path("content"));
                if (text.isBlank() || isInjectedContext(text)) continue;
                title = firstLine(text);
            }
        } catch (Exception e) {
            log.debug("Could not scan rollout {}: {}", file, e.toString());
            return null;
        }

        if (cwd.isEmpty() || id == null || id.isEmpty()) return null;
        return new RolloutInfo(file, id, cwd, startedAt, title);
    }

    /** The session id embedded in {@code rollout-<stamp>-<uuid>.jsonl}, or null. */
    private static String sessionIdFromName(String fileName) {
        String core = stripRolloutName(fileName);
        if (core == null || core.length() < 37) return null;
        String tail = core.substring(core.length() - 36);
        return UUID_TAIL.matcher(tail).matches() ? tail : null;
    }

    /** Launch time from the file name as "yyyy-MM-dd HH:mm:ss"; the raw text if it doesn't fit. */
    private static String startedAtFromName(String fileName) {
        String core = stripRolloutName(fileName);
        if (core == null) return "";
        String stamp = core.length() > 37 ? core.substring(0, core.length() - 37) : core;
        var m = NAME_STAMP.matcher(stamp);
        if (!m.matches()) return stamp;
        return m.group(1) + " " + m.group(2) + ":" + m.group(3) + ":" + m.group(4);
    }

    private static String stripRolloutName(String fileName) {
        if (!fileName.startsWith(ROLLOUT_PREFIX) || !fileName.endsWith(ROLLOUT_SUFFIX)) return null;
        return fileName.substring(ROLLOUT_PREFIX.length(), fileName.length() - ROLLOUT_SUFFIX.length());
    }

    /** First non-blank line of a message, capped, for use as a list label. */
    private static String firstLine(String text) {
        for (String line : text.strip().split("\n")) {
            String s = line.strip();
            if (s.isEmpty()) continue;
            return s.length() > TITLE_MAX_CHARS ? s.substring(0, TITLE_MAX_CHARS) + "..." : s;
        }
        return null;
    }

    // =========================================================================
    // Parsing
    // =========================================================================

    /**
     * Tail-read the rollout starting at {@code fromOffset} bytes. Only complete lines (those
     * terminated by a newline) are consumed; a partially-written trailing line is left for a
     * later call. Returns the parsed entries plus the byte offset just past the last consumed
     * newline. When nothing new is complete, returns no entries and {@code fromOffset} unchanged.
     *
     * @param showAll when true, also surface developer/injected-context messages, turn
     *                context, session metadata, encrypted reasoning and unrecognized records
     *                as {@link Kind#SYSTEM}.
     */
    public static Tail parseFrom(Path jsonl, long fromOffset, boolean showAll) throws IOException {
        long size = Files.size(jsonl);
        if (fromOffset < 0) fromOffset = 0;
        if (fromOffset >= size) return new Tail(List.of(), fromOffset);

        try (FileChannel ch = FileChannel.open(jsonl, StandardOpenOption.READ)) {
            ch.position(fromOffset);
            int len = (int) Math.min(size - fromOffset, Integer.MAX_VALUE);
            ByteBuffer bb = ByteBuffer.allocate(len);
            while (bb.hasRemaining() && ch.read(bb) >= 0) { /* fill */ }
            int read = bb.position();
            byte[] buf = bb.array();

            int lastNl = -1;
            for (int i = read - 1; i >= 0; i--) {
                if (buf[i] == '\n') { lastNl = i; break; }
            }
            if (lastNl < 0) return new Tail(List.of(), fromOffset); // no complete line yet

            int consumed = lastNl + 1;
            String text = new String(buf, 0, consumed, StandardCharsets.UTF_8);
            List<Entry> entries = new ArrayList<>();
            Instant turnStart = null;    // timestamp of the user message that opened the current turn
            int lastAssistant = -1;      // index of the latest ASSISTANT entry in this batch (for ctx)
            int start = 0;
            while (start < text.length()) {
                int nl = text.indexOf('\n', start);
                if (nl < 0) break;
                String line = text.substring(start, nl);
                start = nl + 1;

                JsonNode node = tryParse(line);
                if (node == null) continue;

                String type = node.path("type").asText("");
                JsonNode payload = node.path("payload");
                Instant t = parseInstant(node.path("timestamp").asText(""));

                // token_count arrives after the assistant message it describes: patch that
                // entry's footer with the real context usage instead of emitting a new entry.
                if ("event_msg".equals(type) && "token_count".equals(payload.path("type").asText(""))) {
                    if (lastAssistant >= 0) {
                        Entry e = entries.get(lastAssistant);
                        String ctx = contextMeta(payload);
                        if (!ctx.isEmpty() && (e.meta() == null || !e.meta().contains("| ctx "))) {
                            entries.set(lastAssistant, e.withMeta((e.meta() == null ? "" : e.meta()) + ctx));
                        }
                    }
                    continue;
                }

                int firstNew = entries.size();
                boolean opensTurn = parseNode(type, payload, showAll, entries);
                if (opensTurn) turnStart = t;

                // Footer metadata: local date+time for all; time-taken for assistant replies.
                if (t != null) {
                    String dt = DATETIME.format(LocalDateTime.ofInstant(t, ZoneId.systemDefault()));
                    for (int i = firstNew; i < entries.size(); i++) {
                        Entry e = entries.get(i);
                        String meta = dt;
                        if (e.kind() == Kind.ASSISTANT) {
                            if (turnStart != null && !t.isBefore(turnStart)) {
                                meta += " | took " + fmtDuration(turnStart.until(t, ChronoUnit.MILLIS));
                            }
                            lastAssistant = i;
                        }
                        entries.set(i, e.withMeta(meta));
                    }
                } else {
                    for (int i = firstNew; i < entries.size(); i++) {
                        if (entries.get(i).kind() == Kind.ASSISTANT) lastAssistant = i;
                    }
                }
            }
            return new Tail(entries, fromOffset + consumed);
        }
    }

    /**
     * Parse one envelope into zero or more entries. Returns true when the line is a human
     * user message (it opens a turn for the time-taken footer).
     */
    private static boolean parseNode(String type, JsonNode payload, boolean showAll, List<Entry> out) {
        switch (type) {
            case "response_item" -> {
                return parseResponseItem(payload, showAll, out);
            }
            case "event_msg" -> {
                String et = payload.path("type").asText("");
                switch (et) {
                    case "error" -> out.add(new Entry(Kind.SYSTEM,
                            "Error: " + payload.path("message").asText(snippet(payload)), "error", null, true));
                    case "turn_aborted" -> {
                        if (showAll) out.add(new Entry(Kind.SYSTEM,
                                "Turn aborted: " + payload.path("reason").asText(""), et, null, false));
                    }
                    // user_message / agent_message / agent_reasoning / task_* / exec_* / deltas:
                    // UI echoes of response_item records; skipped as duplicates.
                    default -> { }
                }
            }
            case "session_meta" -> {
                if (showAll) out.add(new Entry(Kind.SYSTEM,
                        "Session " + payload.path("id").asText("") + " in " + payload.path("cwd").asText("")
                                + " (codex " + payload.path("cli_version").asText("?") + ")",
                        type, null, false));
            }
            case "turn_context" -> {
                if (showAll) out.add(new Entry(Kind.SYSTEM,
                        "Turn context: approval=" + payload.path("approval_policy").asText("?")
                                + ", sandbox=" + payload.path("sandbox_policy").path("type").asText("?")
                                + (payload.has("model") ? ", model=" + payload.path("model").asText("") : ""),
                        type, null, false));
            }
            case "compacted" -> {
                String msg = payload.path("message").asText("");
                if (!msg.isEmpty()) out.add(new Entry(Kind.SUMMARY, msg, null, null, false));
                else if (showAll) out.add(new Entry(Kind.SYSTEM, "Context compacted", type, null, false));
            }
            default -> {
                if (showAll) {
                    String label = type.isEmpty() ? "(no type)" : type;
                    out.add(new Entry(Kind.SYSTEM, label + ": " + snippet(payload), label, null, false));
                }
            }
        }
        return false;
    }

    /** {@code response_item} payloads: messages, reasoning, tool calls and their outputs. */
    private static boolean parseResponseItem(JsonNode p, boolean showAll, List<Entry> out) {
        String pt = p.path("type").asText("");
        switch (pt) {
            case "message" -> {
                String role = p.path("role").asText("");
                String text = textOf(p.path("content"));
                switch (role) {
                    case "user" -> {
                        if (isInjectedContext(text)) {
                            if (showAll) out.add(new Entry(Kind.SYSTEM, text, "context", null, false));
                            return false;
                        }
                        out.add(new Entry(Kind.USER, text, null, null, false));
                        return true;
                    }
                    case "assistant" -> {
                        if (!text.isEmpty()) out.add(new Entry(Kind.ASSISTANT, text, null, null, false));
                    }
                    case "developer", "system" -> {
                        if (showAll) out.add(new Entry(Kind.SYSTEM, text, role, null, false));
                    }
                    default -> {
                        if (showAll) out.add(new Entry(Kind.SYSTEM, role + ": " + text, role, null, false));
                    }
                }
            }
            case "reasoning" -> {
                StringBuilder sb = new StringBuilder();
                JsonNode summary = p.path("summary");
                if (summary.isArray()) {
                    for (JsonNode part : summary) {
                        String s = part.path("text").asText("");
                        if (s.isEmpty()) continue;
                        if (!sb.isEmpty()) sb.append("\n\n");
                        sb.append(s);
                    }
                }
                if (!sb.isEmpty()) out.add(new Entry(Kind.THINKING, sb.toString(), null, null, false));
                else if (showAll) out.add(new Entry(Kind.THINKING, "(encrypted reasoning)", null, null, false));
            }
            case "function_call" -> {
                String ns = p.path("namespace").asText("");
                String name = p.path("name").asText("");
                String label = ns.isEmpty() ? name : ns + "." + name;
                String args = p.path("arguments").asText("");
                out.add(new Entry(Kind.TOOL_USE, args, label + pathSuffixFromArgs(args),
                        p.path("call_id").asText(""), false));
            }
            case "function_call_output" -> {
                String output = p.path("output").isTextual() ? p.path("output").asText("") : p.path("output").toString();
                out.add(new Entry(Kind.TOOL_RESULT, output, null, p.path("call_id").asText(""),
                        looksLikeFailure(output)));
            }
            case "custom_tool_call" -> {
                String name = p.path("name").asText("");
                String input = p.path("input").asText("");
                // code-mode: `exec` runs JS that calls tools.mcp__hr_mcp__<tool>({path:...}).
                // Surface the files touched in the label so they show without expanding the body.
                String label = "exec".equals(name) ? name + summarizeExecFiles(input) : name;
                out.add(new Entry(Kind.TOOL_USE, input, label, p.path("call_id").asText(""), false));
            }
            case "custom_tool_call_output" -> out.add(new Entry(Kind.TOOL_RESULT,
                    p.path("output").asText(""), null, p.path("call_id").asText(""), false));
            case "local_shell_call" -> out.add(new Entry(Kind.TOOL_USE,
                    p.path("action").toString(), "shell", p.path("call_id").asText(""), false));
            default -> {
                if (showAll) out.add(new Entry(Kind.SYSTEM,
                        "response_item " + (pt.isEmpty() ? "(no type)" : pt) + ": " + snippet(p), pt, null, false));
            }
        }
        return false;
    }

    /** " | ctx 17.7K / 258.4K (7%)" from a token_count payload; "" when unavailable. */
    private static String contextMeta(JsonNode payload) {
        JsonNode info = payload.path("info");
        long used = info.path("last_token_usage").path("input_tokens").asLong(0);
        long window = info.path("model_context_window").asLong(0);
        if (used <= 0) return "";
        if (window > 0) {
            long pct = Math.round(used * 100.0 / window);
            return " | ctx " + fmtTokens(used) + " / " + fmtTokens(window) + " (" + pct + "%)";
        }
        return " | ctx " + fmtTokens(used);
    }

    /**
     * Injected context arrives as a user message whose whole body is one XML-ish element,
     * e.g. {@code <environment_context>...</environment_context>} or {@code <user_instructions>}.
     * A human prompt that merely starts with '<' but has no matching closing tag is kept.
     */
    private static boolean isInjectedContext(String text) {
        String t = text.strip();
        if (!t.startsWith("<")) return false;
        int gt = t.indexOf('>');
        if (gt <= 1) return false;
        String tag = t.substring(1, gt).split("[\\s/]")[0];
        if (tag.isEmpty() || !tag.matches("[A-Za-z_][A-Za-z0-9_-]*")) return false;
        return t.endsWith("</" + tag + ">") || t.endsWith("/>");
    }

    /** Shell outputs embed an exit code; treat a non-zero one as an error for the red styling. */
    private static boolean looksLikeFailure(String output) {
        if (output == null) return false;
        String t = output.strip();
        if (!t.startsWith("{")) return false;
        try {
            JsonNode n = mapper.readTree(t);
            JsonNode code = n.path("metadata").path("exit_code");
            return code.isNumber() && code.asInt() != 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** Content is an array of {type:input_text|output_text, text} parts; join their text. */
    private static String textOf(JsonNode content) {
        if (content.isTextual()) return content.asText("");
        if (!content.isArray()) return "";
        StringBuilder sb = new StringBuilder();
        for (JsonNode part : content) {
            String pt = part.path("type").asText("");
            if (pt.endsWith("text")) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(part.path("text").asText(""));
            } else if (pt.endsWith("image")) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append("[image]");
            }
        }
        return sb.toString();
    }

    private static JsonNode tryParse(String line) {
        if (line.isBlank()) return null;
        try {
            return mapper.readTree(line);
        } catch (Exception e) {
            return null;
        }
    }

    private static Instant parseInstant(String isoUtc) {
        if (isoUtc == null || isoUtc.isBlank()) return null;
        try {
            return Instant.parse(isoUtc);
        } catch (Exception e) {
            return null;
        }
    }

    private static String snippet(JsonNode node) {
        String raw = node.toString();
        return raw.length() > 500 ? raw.substring(0, 500) + "..." : raw;
    }

    // =========================================================================
    // File extraction (surface exec / tool paths in the label, no expand needed)
    // =========================================================================

    // Tool names whose file argument is a read vs a write, keyed by the bare name (after the
    // last "__"). Mirrors HeadlessRiderTools' file tool set. Unknown tools with a path show "?".
    private static final Set<String> READ_TOOLS = Set.of(
            "read_file", "tail_file", "grep", "glob", "list_dir", "file_info", "file_exists",
            "diff", "delta");
    private static final Set<String> WRITE_TOOLS = Set.of(
            "write_file", "edit", "create_dir", "delete_file", "move_file", "copy_file",
            "rename_file", "webget");

    // A tool call inside the exec JS: `...read_file({ path: "..." ...})`. The identifier just
    // before "({" carries the full name (e.g. mcp__hr_mcp__read_file); path is its first field.
    private static final java.util.regex.Pattern EXEC_TOOL_CALL =
            java.util.regex.Pattern.compile("([A-Za-z0-9_]+)\\s*\\(\\s*\\{[^{}]*?path\\s*:\\s*\"([^\"]+)\"");
    private static final int MAX_FILES_IN_LABEL = 6;

    /**
     * Scan an exec JS body for {@code tools.*__<tool>({path:"..."})} calls and summarise the
     * files as " — R: a, b | W: c" (leaf names; reads and writes grouped, capped). Returns ""
     * when no file-bearing tool call is found (e.g. a pure computation).
     */
    private static String summarizeExecFiles(String js) {
        if (js == null || js.isEmpty()) return "";
        java.util.LinkedHashSet<String> reads = new java.util.LinkedHashSet<>();
        java.util.LinkedHashSet<String> writes = new java.util.LinkedHashSet<>();
        java.util.LinkedHashSet<String> other = new java.util.LinkedHashSet<>();
        var m = EXEC_TOOL_CALL.matcher(js);
        while (m.find()) {
            String tool = shortTool(m.group(1));
            String leaf = leaf(m.group(2));
            if (WRITE_TOOLS.contains(tool)) writes.add(leaf);
            else if (READ_TOOLS.contains(tool)) reads.add(leaf);
            else other.add(leaf);
        }
        return formatFileGroups(reads, writes, other);
    }

    /** Append a file leaf to a normal tool_use label when its arguments carry a path. */
    private static String pathSuffixFromArgs(String argsJson) {
        if (argsJson == null || argsJson.isBlank()) return "";
        try {
            JsonNode a = mapper.readTree(argsJson);
            String path = a.path("path").asText("");
            if (path.isEmpty()) path = a.path("file").asText("");
            if (!path.isEmpty()) return " " + leaf(path);
        } catch (Exception ignored) {
            // arguments may be a partial/streamed fragment; no suffix then.
        }
        return "";
    }

    private static String shortTool(String ident) {
        int i = ident.lastIndexOf("__");
        return i >= 0 ? ident.substring(i + 2) : ident;
    }

    /** Last path segment (file name), for either separator; falls back to the whole string. */
    private static String leaf(String path) {
        if (path == null || path.isEmpty()) return path;
        int i = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return i >= 0 && i < path.length() - 1 ? path.substring(i + 1) : path;
    }

    private static String formatFileGroups(Set<String> reads, Set<String> writes, Set<String> other) {
        StringBuilder sb = new StringBuilder();
        appendGroup(sb, "R", reads);
        appendGroup(sb, "W", writes);
        appendGroup(sb, "?", other);
        return sb.isEmpty() ? "" : " —" + sb;
    }

    private static void appendGroup(StringBuilder sb, String tag, Set<String> files) {
        if (files.isEmpty()) return;
        if (!sb.isEmpty()) sb.append(" |");
        sb.append(' ').append(tag).append(": ");
        int n = 0;
        for (String f : files) {
            if (n == MAX_FILES_IN_LABEL) { sb.append(", …"); break; }
            if (n > 0) sb.append(", ");
            sb.append(f);
            n++;
        }
    }

    private static String fmtDuration(long ms) {
        if (ms < 1000) return ms + "ms";
        double s = ms / 1000.0;
        if (s < 60) return String.format("%.1fs", s);
        long mins = (long) (s / 60);
        long secs = Math.round(s - mins * 60);
        return mins + "m " + secs + "s";
    }

    private static String fmtTokens(long n) {
        if (n >= 1_000_000) return String.format("%.1fM", n / 1_000_000.0);
        if (n >= 1_000) return String.format("%.1fK", n / 1_000.0);
        return Long.toString(n);
    }
}
