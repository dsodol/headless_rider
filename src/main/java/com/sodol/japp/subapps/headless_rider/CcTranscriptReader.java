package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Mines Claude Code's own on-disk session transcript and parses it into displayable entries.
 *
 * <p>Claude Code persists every session as an append-only JSON Lines file at
 * {@code <CLAUDE_CONFIG_DIR>/projects/<encoded-cwd>/<session-id>.jsonl} (the config dir
 * defaults to {@code %USERPROFILE%/.claude} but HeadlessRider may point it elsewhere). The
 * encoded directory name is the absolute working directory with every non-alphanumeric
 * character replaced by {@code -} (e.g. {@code C:\Users\dsodo\project\2026\headless_rider}
 * becomes {@code C--Users-dsodo-project-2026-headless-rider}).</p>
 *
 * <p>The session id is the same UUID {@link ClaudeCodeUiFrame} passes to
 * {@code --session-id}/{@code --resume}, so a frame already holds everything needed to find
 * its transcript. This class is a pure on-disk consumer — it never touches the live process.
 * It produces {@link Entry} records; rendering them (into HeadlessRider's shared WebView2
 * surface) is the caller's job.</p>
 *
 * <p>Because the file is append-only and grows while the live session runs, the reader is
 * built for <em>tailing</em>: {@link #parseFrom} reads only the bytes after a caller-held
 * byte offset and returns the new offset, so a UI can poll cheaply and append just the new
 * entries instead of re-reading and re-rendering the whole file.</p>
 *
 * <p>Stateless: all methods are static and take their inputs explicitly. The read cursor
 * (byte offset) lives with the caller, not here.</p>
 */
public final class CcTranscriptReader {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper mapper = new ObjectMapper();

    private CcTranscriptReader() {}

    /** One displayable line of the transcript. Fields used depend on {@code kind}. */
    public enum Kind { USER, ASSISTANT, THINKING, TOOL_USE, TOOL_RESULT, SUMMARY, SYSTEM, CHANNEL }

    /**
     * @param kind     which renderer to use
     * @param text     USER/ASSISTANT/THINKING/SUMMARY/SYSTEM body; TOOL_USE input JSON; TOOL_RESULT output text
     * @param toolName TOOL_USE: the tool name; SYSTEM: the originating line/block type (label only)
     * @param toolId   TOOL_USE / TOOL_RESULT: the linking id (assistant {@code id} == user {@code tool_use_id})
     * @param isError  TOOL_RESULT only
     * @param meta     footer metadata line (date/time, and for assistants time-taken + context), or null
     */
    public record Entry(Kind kind, String text, String toolName, String toolId, boolean isError, String meta) {
        /** Convenience for parsers that don't build meta; {@link #parseFrom} attaches it afterwards. */
        public Entry(Kind kind, String text, String toolName, String toolId, boolean isError) {
            this(kind, text, toolName, toolId, isError, null);
        }

        public Entry withMeta(String meta) {
            return new Entry(kind, text, toolName, toolId, isError, meta);
        }
    }

    /** Result of a tail read: the new entries plus the byte offset to resume from next time. */
    public record Tail(List<Entry> entries, long nextOffset) {}

    /** Encode an absolute cwd to Claude Code's project-folder name: non-alnum -> '-'. */
    static String encode(Path absoluteCwd) {
        return absoluteCwd.toString().replaceAll("[^A-Za-z0-9]", "-");
    }

    /**
     * Locate the transcript file for {@code sessionId} launched in {@code cwd}.
     * Primary: the computed encoded directory. Fallback: scan every project subfolder for a
     * file named {@code <sessionId>.jsonl} (UUID is globally unique, so this survives encoding
     * quirks / CC version changes / a moved working directory). Returns null if not found.
     *
     * <p>Transcripts live under {@code <CLAUDE_CONFIG_DIR>/projects}. {@code claudeConfigDir} is
     * the effective config dir — HeadlessRider's custom Claude Code data dir when that feature is
     * on, or {@code null} to use the default {@code ~/.claude}. Passing the wrong base is why a
     * transcript "isn't found" once the custom data dir is enabled.</p>
     */
    static Path locate(Path claudeConfigDir, Path cwd, String sessionId) {
        if (cwd == null || sessionId == null || sessionId.isEmpty()) return null;

        Path configDir = claudeConfigDir != null
                ? claudeConfigDir
                : Path.of(System.getProperty("user.home"), ".claude");
        Path projects = configDir.resolve("projects");
        if (!Files.isDirectory(projects)) return null;

        String fileName = sessionId + ".jsonl";

        Path primary = projects.resolve(encode(cwd.toAbsolutePath())).resolve(fileName);
        if (Files.isRegularFile(primary)) return primary;

        // Fallback: the encoding may differ across CC versions, or the dir may have moved.
        try (var dirs = Files.newDirectoryStream(projects, Files::isDirectory)) {
            for (Path dir : dirs) {
                Path candidate = dir.resolve(fileName);
                if (Files.isRegularFile(candidate)) return candidate;
            }
        } catch (IOException e) {
            log.warn("Failed to scan {} for {}", projects, fileName, e);
        }
        return null;
    }

    /**
     * Scan the transcript for {@code bridge-session} lines and return the most recent
     * {@code bridgeSessionId} (Claude Code may write several across launches). Returns null if
     * none is present yet or the file can't be read — callers poll, so failures are soft.
     */
    static String findBridgeSessionId(Path jsonl) {
        try {
            String found = null;
            for (String line : Files.readAllLines(jsonl, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                JsonNode node;
                try {
                    node = mapper.readTree(line);
                } catch (Exception e) {
                    continue;
                }
                if ("bridge-session".equals(node.path("type").asText(""))) {
                    String id = node.path("bridgeSessionId").asText("");
                    if (!id.isEmpty()) found = id; // keep the last occurrence
                }
            }
            return found;
        } catch (IOException e) {
            log.warn("Failed to read transcript for bridge id: {}", jsonl, e);
            return null;
        }
    }

    /**
     * Read the whole JSONL transcript and parse it into ordered displayable entries.
     * Convenience over {@link #parseFrom} from offset 0 with default (non-verbose) filtering.
     * Throws on a read failure so the caller can report it.
     */
    static List<Entry> parse(Path jsonl) throws IOException {
        return parseFrom(jsonl, 0, false).entries();
    }

    /**
     * Tail-read the transcript starting at {@code fromOffset} bytes. Only <em>complete</em>
     * lines (those terminated by a newline) are consumed; a partially-written trailing line is
     * left for a later call. Returns the parsed entries plus the byte offset just past the last
     * consumed newline. When nothing new is complete, returns no entries and {@code fromOffset}
     * unchanged.
     *
     * <p>Cutting the buffer at a newline byte (0x0A) is always a safe UTF-8 boundary — 0x0A can
     * never be a continuation byte — so the consumed prefix decodes cleanly.</p>
     *
     * @param showAll when true, also surface lines/blocks normally hidden as noise (system
     *                lines, redacted thinking, and any unrecognized type) as {@link Kind#SYSTEM}.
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
            Instant turnStart = null;  // timestamp of the user/channel line that opened the current turn
            int start = 0;
            while (start < text.length()) {
                int nl = text.indexOf('\n', start);
                if (nl < 0) break;
                String line = text.substring(start, nl);
                start = nl + 1;

                JsonNode node = tryParse(line);
                if (node == null) continue;  // skip blank / non-JSON / partial lines

                int firstNew = entries.size();
                parseNode(node, showAll, entries);

                Instant t = parseInstant(node.path("timestamp").asText(""));
                String type = node.path("type").asText("");
                if ("user".equals(type)) turnStart = t;  // user OR channel push opens a turn
                attachMeta(entries, firstNew, node, t, turnStart);
            }
            return new Tail(entries, fromOffset + consumed);
        }
    }

    private static JsonNode tryParse(String line) {
        if (line.isBlank()) return null;
        try {
            return mapper.readTree(line);
        } catch (Exception e) {
            return null;
        }
    }

    /** Parse a single (already-decoded) JSONL node into zero or more entries. */
    private static void parseNode(JsonNode node, boolean showAll, List<Entry> out) {
        String type = node.path("type").asText("");
        switch (type) {
            case "summary" -> {
                String s = node.path("summary").asText("");
                if (!s.isEmpty()) out.add(new Entry(Kind.SUMMARY, s, null, null, false));
            }
            case "user" -> parseUser(node, showAll, out);
            case "assistant" -> parseAssistant(node.path("message").path("content"), showAll, out);
            case "system" -> {
                if (showAll) out.add(new Entry(Kind.SYSTEM, systemText(node), "system", null, false));
            }
            default -> {
                // file-history-snapshot / queue-operation / bridge-session / future types.
                if (showAll) {
                    String label = type.isEmpty() ? "(no type)" : type;
                    out.add(new Entry(Kind.SYSTEM, label + ": " + snippet(node), label, null, false));
                }
            }
        }
    }

    private static final DateTimeFormatter DATETIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** Assumed model context window for the transcript (the JSONL doesn't record the real size). */
    private static final long ASSUMED_CONTEXT_WINDOW = 1_000_000L;

    /**
     * Build the footer metadata for every entry this line produced: local date+time for all, plus
     * time-taken (since the turn opened) and context-used for assistant replies. Entries from one
     * line share the line's timestamp.
     */
    private static void attachMeta(List<Entry> entries, int firstNew, JsonNode node,
                                   Instant t, Instant turnStart) {
        if (t == null) return;
        String dt = DATETIME.format(LocalDateTime.ofInstant(t, ZoneId.systemDefault()));
        String assistantExtra = null;  // computed once per line, shared by its assistant entries
        for (int i = firstNew; i < entries.size(); i++) {
            Entry e = entries.get(i);
            String meta = dt;
            if (e.kind() == Kind.ASSISTANT) {
                if (assistantExtra == null) assistantExtra = assistantMeta(node, t, turnStart);
                meta = dt + assistantExtra;
            }
            entries.set(i, e.withMeta(meta));
        }
    }

    /** " | took 22.3s | ctx 32.2K / 1M (3%)" from an assistant line's timing + usage block. */
    private static String assistantMeta(JsonNode node, Instant t, Instant turnStart) {
        StringBuilder sb = new StringBuilder();
        if (turnStart != null && !t.isBefore(turnStart)) {
            sb.append(" | took ").append(fmtDuration(turnStart.until(t, ChronoUnit.MILLIS)));
        }
        long ctx = contextTokens(node);
        if (ctx > 0) {
            long pct = Math.round(ctx * 100.0 / ASSUMED_CONTEXT_WINDOW);
            sb.append(" | ctx ").append(fmtTokens(ctx)).append(" / 1M (").append(pct).append("%)");
        }
        return sb.toString();
    }

    /** Prompt (context) size for an assistant turn = input + cache-creation + cache-read tokens. */
    private static long contextTokens(JsonNode node) {
        JsonNode usage = node.path("message").path("usage");
        if (usage.isMissingNode() || usage.isNull()) return 0;
        // Per-iteration entries carry the real prompt size; the last one is the latest context.
        JsonNode iters = usage.path("iterations");
        JsonNode u = (iters.isArray() && !iters.isEmpty()) ? iters.get(iters.size() - 1) : usage;
        return u.path("input_tokens").asLong(0)
                + u.path("cache_creation_input_tokens").asLong(0)
                + u.path("cache_read_input_tokens").asLong(0);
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

    private static Instant parseInstant(String isoUtc) {
        if (isoUtc == null || isoUtc.isBlank()) return null;
        try {
            return Instant.parse(isoUtc);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * User lines are either a human prompt (plain string), an array of tool_result blocks, or a
     * HeadlessRider channel push. Channel pushes arrive as type:user too ({@code isMeta:true},
     * {@code origin.kind == "channel"}) but are app notifications, not the human's words, so they
     * render as {@link Kind#CHANNEL} (label carries the channel server, e.g. "hr-channel").
     */
    private static void parseUser(JsonNode node, boolean showAll, List<Entry> out) {
        JsonNode origin = node.path("origin");
        if ("channel".equals(origin.path("kind").asText(""))) {
            String server = origin.path("server").asText("channel");
            String body = stripChannelWrapper(node.path("message").path("content").asText(""));
            out.add(new Entry(Kind.CHANNEL, body, server, null, false));
            return;
        }

        JsonNode content = node.path("message").path("content");
        if (content.isTextual()) {
            out.add(new Entry(Kind.USER, content.asText(""), null, null, false));
            return;
        }
        if (content.isArray()) {
            for (JsonNode block : content) {
                String bt = block.path("type").asText("");
                switch (bt) {
                    case "text" -> out.add(new Entry(Kind.USER, block.path("text").asText(""), null, null, false));
                    case "tool_result" -> out.add(new Entry(Kind.TOOL_RESULT,
                            textOf(block.path("content")), null,
                            block.path("tool_use_id").asText(""),
                            block.path("is_error").asBoolean(false)));
                    default -> {
                        if (showAll) out.add(new Entry(Kind.SYSTEM,
                                "user block: " + (bt.isEmpty() ? snippet(block) : bt), bt, null, false));
                    }
                }
            }
        }
    }

    /** Assistant content is an array of text / thinking / tool_use blocks. */
    private static void parseAssistant(JsonNode content, boolean showAll, List<Entry> out) {
        if (!content.isArray()) return;
        for (JsonNode block : content) {
            String bt = block.path("type").asText("");
            switch (bt) {
                case "text" -> out.add(new Entry(Kind.ASSISTANT, block.path("text").asText(""), null, null, false));
                case "thinking" -> {
                    // Claude Code often stores only the encrypted `signature` and leaves `thinking`
                    // empty (redacted thinking). Hidden by default; a placeholder when showAll.
                    String thinking = block.path("thinking").asText("");
                    if (!thinking.isBlank()) {
                        out.add(new Entry(Kind.THINKING, thinking, null, null, false));
                    } else if (showAll) {
                        out.add(new Entry(Kind.THINKING, "(redacted thinking)", null, null, false));
                    }
                }
                case "tool_use" -> out.add(new Entry(Kind.TOOL_USE,
                        block.path("input").toString(),
                        block.path("name").asText(""),
                        block.path("id").asText(""), false));
                default -> {
                    if (showAll) out.add(new Entry(Kind.SYSTEM,
                            "assistant block: " + (bt.isEmpty() ? snippet(block) : bt), bt, null, false));
                }
            }
        }
    }

    /** Best-effort human text for a system line: its content/text, else a raw snippet. */
    private static String systemText(JsonNode node) {
        JsonNode c = node.path("content");
        if (!c.isMissingNode() && !c.isNull()) {
            String t = textOf(c);
            if (!t.isEmpty()) return t;
        }
        String t = node.path("text").asText("");
        return !t.isEmpty() ? t : snippet(node);
    }

    /** A short raw-JSON preview, capped so a verbose line can't flood the view. */
    private static String snippet(JsonNode node) {
        String raw = node.toString();
        return raw.length() > 500 ? raw.substring(0, 500) + "..." : raw;
    }

    /**
     * Channel pushes wrap their text as {@code <channel source="...">\n ... \n</channel>}; the
     * source is already shown in the label, so display just the inner text. Falls back to the raw
     * string if the expected wrapper isn't present.
     */
    private static String stripChannelWrapper(String s) {
        String t = s.strip();
        int gt = t.indexOf('>');
        if (t.startsWith("<channel") && gt >= 0 && t.endsWith("</channel>")) {
            return t.substring(gt + 1, t.length() - "</channel>".length()).strip();
        }
        return s;
    }

    /** A tool_result/content node may be a string or an array of {type:text,text:...} blocks. */
    private static String textOf(JsonNode contentNode) {
        if (contentNode.isTextual()) return contentNode.asText("");
        if (contentNode.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : contentNode) {
                if ("text".equals(item.path("type").asText())) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(item.path("text").asText(""));
                }
            }
            return sb.toString();
        }
        return contentNode.toString();
    }
}
