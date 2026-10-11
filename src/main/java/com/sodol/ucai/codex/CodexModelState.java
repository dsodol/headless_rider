package com.sodol.ucai.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.sodol.ucai.session.ModelState;

import java.util.LinkedHashMap;
import java.util.Map;

/** Replays reported app-server settings. Thread defaults and turn reroutes have separate lifetimes. */
final class CodexModelState {
    private final Map<String, ModelState> threads = new LinkedHashMap<>();
    private final Map<String, ModelState> turns = new LinkedHashMap<>();
    private final Map<String, String> running = new LinkedHashMap<>();
    private String root = "";
    private ModelState opening = ModelState.UNKNOWN;

    void clear() {
        threads.clear();
        turns.clear();
        running.clear();
        root = "";
        opening = ModelState.UNKNOWN;
    }

    ModelState current() { return threads.getOrDefault(root, opening); }

    String activeTurn(String thread) { return running.getOrDefault(thread.isEmpty() ? root : thread, ""); }

    ModelState turn(String id, boolean live) {
        ModelState saved = turns.get(id);
        if (saved != null) return saved;
        // Imported history has no per-turn model metadata. Today's settings cannot label it.
        ModelState state = live ? current() : ModelState.UNKNOWN;
        if (live) turns.put(id, state);
        return state;
    }

    ModelState observe(JsonNode envelope, String direction) {
        String method = envelope.path("method").asText();
        JsonNode params = envelope.path("params");
        String thread = params.path("threadId").asText(root);
        String turn = params.path("turnId").asText(params.path("turn").path("id").asText());
        if ("out".equals(direction)) {
            if ("thread/start".equals(method) || "thread/resume".equals(method)) {
                if ("thread/resume".equals(method)) root = thread;
                opening = ModelState.UNKNOWN.model(params.path("model"), true)
                        .effort(params.path("config").path("model_reasoning_effort"), true);
            } else if ("turn/start".equals(method)) {
                ModelState state = threads.getOrDefault(thread, current()).model(params.path("model"), true)
                        .effort(params.path("effort"), true);
                threads.put(thread, state);
            }
        } else if ("ucai/response".equals(method)) {
            String request = params.path("requestMethod").asText();
            JsonNode result = params.path("result");
            if ("thread/start".equals(request) || "thread/resume".equals(request)) {
                root = result.path("thread").path("id").asText(root);
                ModelState state = opening.model(result.path("model"), false)
                        .effort(result.path("reasoningEffort"), false);
                threads.put(root, state);
            }
        } else if ("in".equals(direction)) {
            if ("thread/started".equals(method)) {
                JsonNode started = params.path("thread");
                thread = started.path("id").asText(thread);
                // Child threads must never replace the session's root settings.
                ModelState state = threads.getOrDefault(thread, ModelState.UNKNOWN)
                        .model(started.path("model"), false).effort(started.path("reasoningEffort"), false);
                threads.put(thread, state);
            } else if ("thread/settings/updated".equals(method)) {
                JsonNode settings = params.path("threadSettings");
                ModelState state = threads.getOrDefault(thread, ModelState.UNKNOWN)
                        .model(settings.path("model"), false).effort(settings.path("effort"), false);
                threads.put(thread, state);
                String active = running.get(thread);
                if (active != null) turns.put(active, state);
            } else if ("model/rerouted".equals(method)) {
                ModelState state = turns.getOrDefault(turn, threads.getOrDefault(thread, ModelState.UNKNOWN));
                turns.put(turn, state.model(params.path("toModel"), false));
            }
            if (!turn.isEmpty()) {
                turns.putIfAbsent(turn, threads.getOrDefault(thread, ModelState.UNKNOWN));
                if ("turn/started".equals(method)) running.put(thread, turn);
                if ("turn/completed".equals(method)) running.remove(thread, turn);
            }
        }
        return turn.isEmpty() ? threads.getOrDefault(thread, current())
                : turns.getOrDefault(turn, ModelState.UNKNOWN);
    }
}
