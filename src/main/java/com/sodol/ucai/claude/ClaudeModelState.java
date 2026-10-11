package com.sodol.ucai.claude;

import com.fasterxml.jackson.databind.JsonNode;
import com.sodol.ucai.session.ModelState;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Claude reports the model per message; CLI effort is retained as requested, not inferred. */
final class ClaudeModelState {
    private final Map<String, ModelState> channels = new LinkedHashMap<>();
    private final Map<String, ModelState> messages = new LinkedHashMap<>();
    private final Set<String> live = new HashSet<>();

    void clear() { channels.clear(); messages.clear(); live.clear(); }

    static String channel(JsonNode envelope) { return envelope.path("parent_tool_use_id").asText("root"); }

    ModelState current(JsonNode envelope) {
        return channels.getOrDefault(channel(envelope), ModelState.UNKNOWN);
    }

    void observe(JsonNode envelope, String direction) {
        String method = envelope.path("method").asText();
        JsonNode params = envelope.path("params");
        if ("ucai/modelSettings".equals(method)) {
            channels.put("root", ModelState.requested(params.path("model").asText(), params.path("effort").asText()));
        } else if ("ucai/raw".equals(method) && "launch".equals(params.path("kind").asText())) {
            // Older journals already contain exact launch arguments.
            String model = "", effort = "";
            JsonNode arguments = params.path("arguments");
            for (int index = 0; index + 1 < arguments.size(); index++) {
                if ("--model".equals(arguments.path(index).asText())) model = arguments.path(++index).asText();
                else if ("--effort".equals(arguments.path(index).asText())) effort = arguments.path(++index).asText();
            }
            channels.clear();
            channels.put("root", ModelState.requested(model, effort));
        } else if ("in".equals(direction) && "system".equals(envelope.path("type").asText())
                && "init".equals(envelope.path("subtype").asText())) {
            channels.put(channel(envelope), current(envelope).model(envelope.path("model"), false));
        }
    }

    ModelState message(String id, JsonNode message, JsonNode envelope, boolean historical) {
        ModelState state = messages.get(id);
        if (state == null || (!historical && live.add(id)))
            state = historical ? ModelState.UNKNOWN : current(envelope);
        if (!historical) live.add(id);
        state = state.model(message.path("model"), false);
        messages.put(id, state);
        return state;
    }

    ModelState message(String id) { return messages.getOrDefault(id, ModelState.UNKNOWN); }
}
