package com.sodol.ucai.anthropic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.ucai.session.ModelState;

import java.util.LinkedHashMap;
import java.util.Map;

/** Request settings are scoped to a single API round; the model the response names takes precedence. */
final class AnthropicModelState {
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
        if ("anthropic/request".equals(method)) request(turn, key, params);
        else if ("ucai/raw".equals(method) && "http-request".equals(params.path("kind").asText())) {
            // The request trace holds a request summary with no credentials or message bodies.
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
        } else if ("anthropic/event".equals(method)) {
            if (completed.contains(key)) return rounds.getOrDefault(key, ModelState.UNKNOWN);
            JsonNode data = params.path("data");
            if ("message_start".equals(data.path("type").asText())) {
                current = rounds.getOrDefault(key, ModelState.UNKNOWN).model(data.path("message").path("model"), false);
                rounds.put(key, current);
                turns.put(turn, current);
            } else if ("content_block_start".equals(data.path("type").asText())) {
                JsonNode block = data.path("content_block");
                if ("tool_use".equals(block.path("type").asText()) && !block.path("id").asText().isEmpty())
                    tools.put(block.path("id").asText(), key);
            }
        } else if ("anthropic/message".equals(method)) {
            current = rounds.getOrDefault(key, ModelState.UNKNOWN).model(params.path("model"), false);
            rounds.put(key, current);
            turns.put(turn, current);
            completed.add(key);
            for (JsonNode block : params.path("message").path("content"))
                if ("tool_use".equals(block.path("type").asText()) && !block.path("id").asText().isEmpty())
                    tools.put(block.path("id").asText(), key);
        } else if ("anthropic/toolResult".equals(method)) {
            String round = tools.get(params.path("callId").asText());
            if (round != null) return rounds.getOrDefault(round, ModelState.UNKNOWN);
        }
        return params.has("round") ? rounds.getOrDefault(key, ModelState.UNKNOWN)
                : turns.getOrDefault(turn, turn.isEmpty() ? current : ModelState.UNKNOWN);
    }

    private void request(String turn, String key, JsonNode body) {
        String effort = body.path("output_config").path("effort").asText("");
        JsonNode thinking = body.path("thinking");
        if ("disabled".equals(thinking.path("type").asText())) effort = effort.isEmpty() ? "no thinking" : effort + ", no thinking";
        else if (effort.isEmpty() && thinking.path("budget_tokens").asLong(0) > 0)
            effort = "budget " + thinking.path("budget_tokens").asLong();
        current = ModelState.requested(body.path("model").asText(), effort);
        rounds.putIfAbsent(key, current);
        turns.put(turn, rounds.get(key));
    }
}
