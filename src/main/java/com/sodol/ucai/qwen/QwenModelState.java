package com.sodol.ucai.qwen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.ucai.session.ModelState;

import java.util.LinkedHashMap;
import java.util.Map;

/** Request settings are scoped to a single API round; response models take precedence. */
final class QwenModelState {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Map<String, ModelState> rounds = new LinkedHashMap<>();
    private final Map<String, ModelState> turns = new LinkedHashMap<>();
    private final Map<String, String> tools = new LinkedHashMap<>();
    private final java.util.Set<String> completed = new java.util.HashSet<>();
    private ModelState current = ModelState.UNKNOWN;

    void clear() { rounds.clear(); turns.clear(); tools.clear(); completed.clear(); current = ModelState.UNKNOWN; }

    ModelState observe(JsonNode envelope) {
        String method = envelope.path("method").asText();
        JsonNode params = envelope.path("params");
        String turn = params.path("turn").asText();
        String key = turn + ":" + params.path("round").asInt();
        if ("ucai/submission".equals(method)) return ModelState.UNKNOWN;
        if ("qwen/request".equals(method)) request(turn, key, params);
        else if ("ucai/raw".equals(method) && "http-request".equals(params.path("kind").asText())) {
            // Existing journals contain a request summary with no credentials or message bodies.
            String text = params.path("text").asText();
            int newline = text.indexOf('\n');
            if (newline >= 0) {
                try {
                    turn = params.path("runId").asText();
                    key = turn + ":" + params.path("number").asInt();
                    JsonNode body = JSON.readTree(text.substring(newline + 1));
                    if (body != null && body.isObject()) request(turn, key, body);
                } catch (Exception invalid) { /* A partial old trace cannot establish request settings. */ }
            }
        } else if ("qwen/chunk".equals(method) || "qwen/message".equals(method)) {
            if ("qwen/chunk".equals(method) && completed.contains(key))
                return rounds.getOrDefault(key, ModelState.UNKNOWN);
            JsonNode reply = "qwen/chunk".equals(method) ? params.path("chunk") : params;
            current = rounds.getOrDefault(key, ModelState.UNKNOWN).model(reply.path("model"), false);
            rounds.put(key, current);
            turns.put(turn, current);
            if ("qwen/message".equals(method)) {
                completed.add(key);
                rememberTools(key, params.path("message").path("tool_calls"));
            }
            else for (JsonNode choice : reply.path("choices"))
                rememberTools(key, choice.path("delta").path("tool_calls"));
        } else if ("qwen/toolResult".equals(method)) {
            String round = tools.get(params.path("callId").asText());
            if (round != null) return rounds.getOrDefault(round, ModelState.UNKNOWN);
        }
        return params.has("round") ? rounds.getOrDefault(key, ModelState.UNKNOWN)
                : turns.getOrDefault(turn, turn.isEmpty() ? current : ModelState.UNKNOWN);
    }

    private void request(String turn, String key, JsonNode body) {
        String effort = body.path("reasoning_effort").asText("");
        if (body.has("enable_thinking") && !body.path("enable_thinking").asBoolean()) effort = "none";
        else if (effort.isEmpty() && body.path("thinking_budget").asLong(0) > 0)
            effort = "budget " + body.path("thinking_budget").asLong();
        current = ModelState.requested(body.path("model").asText(), effort);
        rounds.putIfAbsent(key, current);
        turns.put(turn, rounds.get(key));
    }

    private void rememberTools(String round, JsonNode calls) {
        for (JsonNode call : calls)
            if (!call.path("id").asText().isEmpty()) tools.put(call.path("id").asText(), round);
    }
}
