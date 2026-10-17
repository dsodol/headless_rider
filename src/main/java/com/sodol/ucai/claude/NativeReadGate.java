package com.sodol.ucai.claude;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.subapps.headless_rider.ClaudeCodeClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/**
 * Lets Claude's own Read tool open the image files a session names, and refuses every other
 * native read so text stays with the MCP read_file tool. Registered as a PreToolUse hook on Read
 * when a session enables native Read for images without selecting Read among its built-in tools;
 * Claude renders PNG, JPEG, GIF and WebP read this way as images.
 *
 * <p>A pattern is an absolute path glob written with forward or backward slashes: {@code *} matches
 * within one path segment, {@code **} across segments, {@code ?} one character and {@code {a,b}}
 * lists alternatives. Matching is case-insensitive, as Windows paths are.
 */
public final class NativeReadGate {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();
    /** The image types Claude accepts as visual input. */
    public static final String IMAGE_EXTENSIONS = "{png,jpg,jpeg,gif,webp}";
    private static final String WILDCARDS = "*?{[";

    private final Path directory;
    private final List<String> patterns;
    private final List<Pattern> matchers = new ArrayList<>();

    /** directory resolves relative file paths Claude passes to Read; patterns are validated. */
    public NativeReadGate(Path directory, List<String> patterns) {
        this.directory = directory.toAbsolutePath().normalize();
        this.patterns = List.copyOf(patterns);
        for (String pattern : patterns) matchers.add(regex(normalize(validate(pattern))));
    }

    /** The pattern as written, or an IllegalArgumentException naming what is wrong with it. */
    public static String validate(String pattern) {
        if (pattern == null || pattern.isBlank()) throw new IllegalArgumentException("Image patterns must not be blank.");
        String normalized = normalize(pattern);
        int wildcard = normalized.length();
        for (int index = 0; index < normalized.length(); index++)
            if (WILDCARDS.indexOf(normalized.charAt(index)) >= 0) { wildcard = index; break; }
        String prefix = normalized.substring(0, wildcard);
        try {
            if (prefix.isEmpty() || !Path.of(prefix).isAbsolute())
                throw new IllegalArgumentException("Image patterns start with an absolute directory: " + pattern);
        } catch (InvalidPathException error) {
            throw new IllegalArgumentException("Image pattern is not a path: " + pattern, error);
        }
        return pattern;
    }

    /** The pattern for every supported image beneath a chosen directory. */
    public static String patternFor(Path directory) {
        String root = directory.toAbsolutePath().normalize().toString().replace('\\', '/');
        return (root.endsWith("/") ? root : root + "/") + "**/*." + IMAGE_EXTENSIONS;
    }

    public List<String> patterns() { return patterns; }

    /** True when the file, resolved against the session directory, matches a pattern. */
    public boolean allows(String filePath) {
        if (filePath == null || filePath.isBlank()) return false;
        Path path;
        try { path = Path.of(filePath.trim()); }
        catch (InvalidPathException error) { return false; }
        if (!path.isAbsolute()) path = directory.resolve(path);
        path = path.normalize();
        if (Files.exists(path)) {
            try { path = path.toRealPath(); }
            catch (IOException error) { log.debug("Native read gate keeps the normalized path for {}", path, error); }
        }
        String candidate = normalize(path.toString());
        for (Pattern matcher : matchers) if (matcher.matcher(candidate).matches()) return true;
        return false;
    }

    /**
     * The PreToolUse decision for one hook input. A call that is not a Read receives no decision,
     * leaving the native permission flow untouched.
     */
    public ObjectNode decide(JsonNode hookInput) {
        ObjectNode result = JSON.createObjectNode();
        if (hookInput == null || !"Read".equals(hookInput.path("tool_name").asText())) return result;
        String file = hookInput.path("tool_input").path("file_path").asText(null);
        boolean allowed = allows(file);
        log.debug("Native Read of {} {}", file, allowed ? "allowed as an image" : "refused");
        ObjectNode decision = result.putObject("hookSpecificOutput");
        decision.put("hookEventName", "PreToolUse");
        decision.put("permissionDecision", allowed ? "allow" : "deny");
        decision.put("permissionDecisionReason", allowed ? "Image file permitted by the session's native Read patterns."
                : "Native Read is limited to image files matching " + String.join(", ", patterns)
                + ". Read other files with the MCP read_file tool.");
        return result;
    }

    /** Hook handler over the Claude Code control protocol; answers at once, no user interaction. */
    public ClaudeCodeClient.Handler handler() {
        return new ClaudeCodeClient.Handler() {
            @Override public CompletableFuture<JsonNode> handle(ClaudeCodeClient.Request request) {
                return CompletableFuture.completedFuture(decide(request.payload().path("input")));
            }
        };
    }

    /** The sentence appended to the system prompt so Claude knows where native Read applies. */
    public String instruction() {
        return "Your built-in Read tool is enabled only for viewing image files matching these patterns: "
                + String.join(", ", patterns) + ". Read all other files with mcp__ucai__read_file.";
    }

    /** Forward slashes, no repeated separators, lower case: the form both sides are compared in. */
    static String normalize(String path) {
        String result = path.trim().replace('\\', '/');
        result = result.replaceAll("(?<=.)/{2,}", "/");
        return result.toLowerCase(Locale.ROOT);
    }

    /** Glob to anchored regex. A {@code **}/ segment also matches no directory at all. */
    static Pattern regex(String glob) {
        StringBuilder regex = new StringBuilder("^");
        int braces = 0;
        for (int index = 0; index < glob.length(); index++) {
            char c = glob.charAt(index);
            switch (c) {
                case '*' -> {
                    if (index + 1 < glob.length() && glob.charAt(index + 1) == '*') {
                        index++;
                        if (index + 1 < glob.length() && glob.charAt(index + 1) == '/') { index++; regex.append("(?:.*/)?"); }
                        else regex.append(".*");
                    } else regex.append("[^/]*");
                }
                case '?' -> regex.append("[^/]");
                case '{' -> { braces++; regex.append("(?:"); }
                case '}' -> { if (braces > 0) { braces--; regex.append(')'); } else regex.append("\\}"); }
                case ',' -> regex.append(braces > 0 ? "|" : ",");
                default -> {
                    if ("\\.[]()<>+-=!^$|".indexOf(c) >= 0) regex.append('\\');
                    regex.append(c);
                }
            }
        }
        if (braces != 0) throw new IllegalArgumentException("Unbalanced braces in image pattern: " + glob);
        return Pattern.compile(regex.append('$').toString());
    }
}
