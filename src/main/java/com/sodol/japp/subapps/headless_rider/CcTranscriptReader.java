package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * Mines Claude Code's own on-disk session transcript and parses it into displayable entries.
 *
 * <p>Claude Code persists every session as an append-only JSON Lines file at
 * {@code %USERPROFILE%/.claude/projects/<encoded-cwd>/<session-id>.jsonl}. The encoded
 * directory name is the absolute working directory with every non-alphanumeric character
 * replaced by {@code -} (e.g. {@code C:\Users\dsodo\project\2026\headless_rider} becomes
 * {@code C--Users-dsodo-project-2026-headless-rider}).</p>
 *
 * <p>The session id is the same UUID {@link ClaudeCodeUiFrame} passes to
 * {@code --session-id}/{@code --resume}, so a frame already holds everything needed to find
 * its transcript. This class is a pure on-disk consumer — it never touches the live process.
 * It produces {@link Entry} records; rendering them (into HeadlessRider's shared WebView2
 * surface) is the caller's job.</p>
 *
 * <p>Stateless: all methods are static and take their inputs explicitly.</p>
 */
final class CcTranscriptReader {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper mapper = new ObjectMapper();

    private CcTranscriptReader() {}

    /** One displayable line of the transcript. Fields used depend on {@code kind}. */
    enum Kind { USER, ASSISTANT, THINKING, TOOL_USE, TOOL_RESULT, SUMMARY }

    /**
     * @param kind     which renderer to use
     * @param text     USER/ASSISTANT/THINKING/SUMMARY body; TOOL_USE input JSON; TOOL_RESULT output text
     * @param toolName TOOL_USE only: the tool name
     * @param toolId   TOOL_USE / TOOL_RESULT: the linking id (assistant {@code id} == user {@code tool_use_id})
     * @param isError  TOOL_RESULT only
     */
    record Entry(Kind kind, String text, String toolName, String toolId, boolean isError) {}

    /** Encode an absolute cwd to Claude Code's project-folder name: non-alnum -> '-'. */
    static String encode(Path absoluteCwd) {
        return absoluteCwd.toString().replaceAll("[^A-Za-z0-9]", "-");
    }

    /**
     * Locate the transcript file for {@code sessionId} launched in {@code cwd}.
     * Primary: the computed encoded directory. Fallback: scan every project subfolder for a
     * file named {@code <sessionId>.jsonl} (UUID is globally unique, so this survives encoding
     * quirks / CC version changes / a moved working directory). Returns null if not found.
     */
    static Path locate(Path cwd, String sessionId) {
        if (cwd == null || sessionId == null || sessionId.isEmpty()) return null;

        Path projects = Path.of(System.getProperty("user.home"), ".claude", "projects");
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
     * Read the JSONL transcript and parse it into ordered displayable entries: user prompts,
     * assistant text/thinking, tool calls, and tool results, in file (append) order.
     * Malformed lines are skipped. Throws on a read failure so the caller can report it.
     */
    static List<Entry> parse(Path jsonl) throws IOException {
        List<String> lines = Files.readAllLines(jsonl, StandardCharsets.UTF_8);
        List<Entry> entries = new ArrayList<>();

        for (String line : lines) {
            if (line.isBlank()) continue;
            JsonNode node;
            try {
                node = mapper.readTree(line);
            } catch (Exception e) {
                continue; // skip non-JSON / partial lines
            }

            switch (node.path("type").asText("")) {
                case "summary" -> {
                    String s = node.path("summary").asText("");
                    if (!s.isEmpty()) entries.add(new Entry(Kind.SUMMARY, s, null, null, false));
                }
                case "user" -> parseUser(node.path("message").path("content"), entries);
                case "assistant" -> parseAssistant(node.path("message").path("content"), entries);
                default -> { /* system / file-history-snapshot / queue-operation: skip noise */ }
            }
        }
        return entries;
    }

    /** User content is either a plain prompt string or an array of tool_result blocks. */
    private static void parseUser(JsonNode content, List<Entry> out) {
        if (content.isTextual()) {
            out.add(new Entry(Kind.USER, content.asText(""), null, null, false));
            return;
        }
        if (content.isArray()) {
            for (JsonNode block : content) {
                switch (block.path("type").asText("")) {
                    case "text" -> out.add(new Entry(Kind.USER, block.path("text").asText(""), null, null, false));
                    case "tool_result" -> out.add(new Entry(Kind.TOOL_RESULT,
                            textOf(block.path("content")), null,
                            block.path("tool_use_id").asText(""),
                            block.path("is_error").asBoolean(false)));
                    default -> { /* ignore */ }
                }
            }
        }
    }

    /** Assistant content is an array of text / thinking / tool_use blocks. */
    private static void parseAssistant(JsonNode content, List<Entry> out) {
        if (!content.isArray()) return;
        for (JsonNode block : content) {
            switch (block.path("type").asText("")) {
                case "text" -> out.add(new Entry(Kind.ASSISTANT, block.path("text").asText(""), null, null, false));
                case "thinking" -> {
                    // Claude Code often stores only the encrypted `signature` and leaves `thinking`
                    // empty (redacted thinking). Skip those — there is no text to show.
                    String thinking = block.path("thinking").asText("");
                    if (!thinking.isBlank()) out.add(new Entry(Kind.THINKING, thinking, null, null, false));
                }
                case "tool_use" -> out.add(new Entry(Kind.TOOL_USE,
                        block.path("input").toString(),
                        block.path("name").asText(""),
                        block.path("id").asText(""), false));
                default -> { /* ignore other block kinds */ }
            }
        }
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
