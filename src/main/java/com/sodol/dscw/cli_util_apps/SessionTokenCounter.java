package com.sodol.dscw.cli_util_apps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Reconstructs a HeadlessRider session into Messages-API-shaped form and asks
 * Anthropic's count_tokens endpoint for the exact token count of the
 * conversation content. Used by:
 *   - CountSessionTokens CLI utility (full reporting).
 *   - HeadlessRiderFrame at session-load time (sanity-check log).
 */
public class SessionTokenCounter {

    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper M = new ObjectMapper();
    private static final String COUNT_URL = "https://api.anthropic.com/v1/messages/count_tokens";
    public static final String DEFAULT_MODEL = "claude-opus-4-5";

    public record Result(long totalTokens, long systemPromptTokens, long userTokens, long assistantTokens,
                         int messageCount, String chatName, String error) {
        public boolean isSuccess() { return error == null; }
    }

    /**
     * Load API key from ~/.japp/.claude_api_key (same convention as
     * ClaudeTokenCounter).
     */
    public static String loadApiKey() {
        Path keyPath = Path.of(System.getProperty("user.home"), ".japp", ".claude_api_key");
        try {
            if (Files.exists(keyPath)) {
                String key = Files.readString(keyPath, StandardCharsets.UTF_8).trim();
                if (!key.isEmpty()) return key;
            }
        } catch (Exception e) {
            log.warn("Failed to read API key from {}: {}", keyPath, e.getMessage());
        }
        return null;
    }

    public static Result count(Path sessionFile, String apiKey, String model) {
        if (apiKey == null || apiKey.isBlank()) {
            return new Result(-1, 0, 0, 0, 0, "", "no API key");
        }
        try {
            List<String> lines = Files.readAllLines(sessionFile, StandardCharsets.UTF_8);
            if (lines.isEmpty()) return new Result(-1, 0, 0, 0, 0, "", "empty session file");

            JsonNode header = M.readTree(lines.get(0));
            String chatName = header.path("chatName").asText("");
            String sysPrompt = header.path("systemPrompt").asText(null);
            if (sysPrompt != null && sysPrompt.isBlank()) sysPrompt = null;

            List<MsgEntry> entries = new ArrayList<>();
            for (int i = 1; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.isBlank()) continue;
                JsonNode node;
                try { node = M.readTree(line); } catch (Exception e) { continue; }
                String type = node.path("type").asText("");
                if (!"assistant".equals(type) && !"user".equals(type)) continue;
                JsonNode parent = node.path("parent_tool_use_id");
                if (!parent.isNull() && !parent.asText("").isEmpty()) continue;
                JsonNode content = node.path("message").path("content");
                if (!content.isArray()) continue;
                entries.add(new MsgEntry(type, deepCopyContent(content), i + 1));
            }

            // Coalesce consecutive same-role messages.
            List<MsgEntry> coalesced = new ArrayList<>();
            for (MsgEntry e : entries) {
                if (!coalesced.isEmpty() && coalesced.get(coalesced.size() - 1).role.equals(e.role)) {
                    ArrayNode merged = (ArrayNode) coalesced.get(coalesced.size() - 1).content;
                    e.content.forEach(merged::add);
                } else {
                    coalesced.add(new MsgEntry(e.role, deepCopyContent(e.content), e.firstLine));
                }
            }
            if (coalesced.isEmpty()) {
                return new Result(0, 0, 0, 0, 0, chatName, "no messages");
            }

            HttpClient http = HttpClient.newHttpClient();
            String mdl = model == null ? DEFAULT_MODEL : model;

            long total = countTokens(http, apiKey, mdl, sysPrompt, coalesced);
            long stub = countTokens(http, apiKey, mdl, null, List.of(stubUser()));
            long sysOnly = sysPrompt == null ? stub
                    : countTokens(http, apiKey, mdl, sysPrompt, List.of(stubUser()));
            long sysTokens = sysOnly - stub;

            List<MsgEntry> userOnly = filterRole(coalesced, "user");
            List<MsgEntry> asstOnly = filterRole(coalesced, "assistant");
            long uTokens = userOnly.isEmpty() ? 0 : countTokens(http, apiKey, mdl, null, userOnly);
            long aTokens = 0;
            if (!asstOnly.isEmpty()) {
                List<MsgEntry> withStub = new ArrayList<>(asstOnly);
                withStub.add(stubUser());
                aTokens = countTokens(http, apiKey, mdl, null, withStub) - stub;
            }

            return new Result(total, sysTokens, uTokens, aTokens, coalesced.size(), chatName, null);
        } catch (Exception e) {
            log.error("count failed: {}", e.getMessage(), e);
            return new Result(-1, 0, 0, 0, 0, "", e.getMessage());
        }
    }

    // ------------------------------------------------------- internal

    public record MsgEntry(String role, ArrayNode content, int firstLine) { }

    public static MsgEntry stubUser() {
        ArrayNode arr = M.createArrayNode();
        ObjectNode block = M.createObjectNode();
        block.put("type", "text");
        block.put("text", "ok");
        arr.add(block);
        return new MsgEntry("user", arr, -1);
    }

    public static List<MsgEntry> filterRole(List<MsgEntry> in, String role) {
        List<MsgEntry> out = new ArrayList<>();
        for (var e : in) if (role.equals(e.role)) out.add(e);
        return out;
    }

    /**
     * Convert CC content blocks for count_tokens. Flattens tool_use / tool_result
     * to text blocks so the request validates without declaring tools.
     */
    public static ArrayNode deepCopyContent(JsonNode original) {
        ArrayNode out = M.createArrayNode();
        for (JsonNode block : original) {
            String t = block.path("type").asText("");
            switch (t) {
                case "text" -> {
                    ObjectNode copy = block.deepCopy();
                    copy.remove("cache_control");
                    out.add(copy);
                }
                case "thinking" -> {
                    ObjectNode txt = M.createObjectNode();
                    txt.put("type", "text");
                    txt.put("text", "[thinking] " + block.path("thinking").asText(""));
                    out.add(txt);
                }
                case "tool_use", "tool_result" -> {
                    ObjectNode txt = M.createObjectNode();
                    txt.put("type", "text");
                    ObjectNode flat = block.deepCopy();
                    flat.remove("cache_control");
                    txt.put("text", flat.toString());
                    out.add(txt);
                }
                default -> {
                    ObjectNode txt = M.createObjectNode();
                    txt.put("type", "text");
                    txt.put("text", block.toString());
                    out.add(txt);
                }
            }
        }
        if (out.isEmpty()) {
            ObjectNode txt = M.createObjectNode();
            txt.put("type", "text");
            txt.put("text", "");
            out.add(txt);
        }
        return out;
    }

    public static long countTokens(HttpClient http, String apiKey, String model,
                                   String systemPrompt, List<MsgEntry> msgs) throws Exception {
        ObjectNode body = M.createObjectNode();
        body.put("model", model);
        if (systemPrompt != null) body.put("system", systemPrompt);
        ArrayNode messages = body.putArray("messages");
        for (MsgEntry e : msgs) {
            ObjectNode m = messages.addObject();
            m.put("role", e.role);
            m.set("content", e.content);
        }
        String json = M.writeValueAsString(body);

        HttpRequest req = HttpRequest.newBuilder(URI.create(COUNT_URL))
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            String b = resp.body();
            log.error("count_tokens HTTP {} body: {}", resp.statusCode(),
                    b.length() > 500 ? b.substring(0, 500) + "..." : b);
            throw new RuntimeException("count_tokens failed " + resp.statusCode());
        }
        JsonNode out = M.readTree(resp.body());
        return out.path("input_tokens").asLong(-1);
    }
}
