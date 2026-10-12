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
            // Older journals carry no ucai/modelSettings note, so the launch arguments are the only
            // record of what was asked for. A note without them says nothing and must not clear the
            // settings note that current journals write immediately before this one.
            JsonNode arguments = params.path("arguments");
            if (arguments.isArray() && !arguments.isEmpty()) {
                channels.clear();
                channels.put("root", ModelState.requested(argument(arguments, "--model"), argument(arguments, "--effort")));
            }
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

    /** A launch flag's value. ClaudeCodeOptions writes --name=value; older journals hold two tokens. */
    private static String argument(JsonNode arguments, String name) {
        for (int index = 0; index < arguments.size(); index++) {
            String argument = arguments.path(index).asText();
            if (argument.startsWith(name + "=")) return argument.substring(name.length() + 1);
            if (argument.equals(name) && index + 1 < arguments.size()) return arguments.path(index + 1).asText();
        }
        return "";
    }
}
