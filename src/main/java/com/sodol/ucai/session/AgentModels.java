package com.sodol.ucai.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.sodol.ucai.qwen.QwenConfig;
import java.util.ArrayList;
import java.util.List;

/**
 * Model and reasoning-effort choices for the session pickers. The static lists seed a picker
 * before any agent is connected; {@link SessionAgent#models} replaces them with the agent's own
 * catalogue. An empty id always means "the agent's own default", matching {@link SessionConfig}.
 * The pickers stay editable, so a model this class does not list can still be typed.
 */
public final class AgentModels {
    private AgentModels() { }

    /** The configured value that leaves the choice to the agent. */
    public static final String DEFAULT = "";

    /**
     * One selectable model. Efforts is empty when the agent advertises no usable per-model efforts;
     * defaultEffort is the level the model runs at when nothing is pinned, so a transcript can name
     * it instead of reporting the bare fact that no override was sent.
     */
    public record Choice(String id, String label, String description, String defaultEffort, List<String> efforts) {
        public Choice(String id, String label) { this(id, label, "", "", List.of()); }
    }

    /** Model id to the effort it uses when none is pinned, for transcripts and pickers. */
    public static java.util.Map<String, String> defaultEfforts(List<Choice> choices) {
        java.util.Map<String, String> result = new java.util.LinkedHashMap<>();
        for (Choice choice : choices)
            if (!choice.id().isEmpty() && !choice.defaultEffort().isEmpty())
                result.put(choice.id(), choice.defaultEffort());
        return result;
    }

    /**
     * Efforts to offer when the agent advertises nothing for the selected model. Support is
     * model-dependent everywhere, so these are a seed: Codex rejects an unsupported pair outright
     * ("'none' is not supported with the 'gpt-6-astra' model"), and only model/list knows the truth.
     */
    public static List<String> efforts(AgentType type) {
        return switch (type) {
            case CODEX, CODEX_TERMINAL -> List.of(DEFAULT, "low", "medium", "high", "xhigh", "max", "ultra");
            case CLAUDE, ANTHROPIC -> List.of(DEFAULT, "low", "medium", "high", "xhigh", "max");
            // Native low/medium/xhigh plus the OpenAI-style aliases Qwen maps onto them.
            case QWEN -> List.of(DEFAULT, "none", "minimal", "low", "medium", "high", "xhigh", "max");
        };
    }

    /** Efforts offered for one model: the model's advertised list, else the agent's full list. */
    public static List<String> efforts(AgentType type, List<Choice> choices, String model) {
        for (Choice choice : choices)
            if (choice.id().equals(model) && !choice.efforts().isEmpty()) return choice.efforts();
        return efforts(type);
    }

    /**
     * Whether the catalogue positively rules this pair out. Only an advertised effort list can
     * disprove a pair; an unknown model or a model that advertises nothing leaves it allowed.
     */
    public static boolean supports(List<Choice> choices, String model, String effort) {
        if (effort == null || effort.isEmpty()) return true;
        for (Choice choice : choices)
            if (choice.id().equals(model) && !choice.efforts().isEmpty()) return choice.efforts().contains(effort);
        return true;
    }

    public static String defaultLabel(AgentType type) { return type.label + " default"; }

    /**
     * Picker text for one choice: the display name with the id, e.g. "Fable 5.2 (fable)", because an
     * alias alone does not say which version it runs; the bare id when the listing names nothing else.
     */
    public static String display(AgentType type, Choice choice) {
        if (choice.id().isEmpty()) return defaultLabel(type);
        return choice.label() == null || choice.label().isEmpty() ? choice.id() : choice.label();
    }

    /** Shown until the agent's own catalogue can be read. */
    public static List<Choice> fallback(AgentType type) {
        List<Choice> choices = new ArrayList<>();
        choices.add(new Choice(DEFAULT, defaultLabel(type)));
        switch (type) {
            // Models retire on published dates, so any list here rots; model/list is authoritative.
            case CODEX -> {
                for (String id : List.of("gpt-6-astra", "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna",
                        "gpt-5-codex", "gpt-5-codex-mini")) choices.add(new Choice(id, id));
            }
            case CLAUDE -> {
                // Claude Code resolves its own aliases, so they never go stale; the catalogue replaces these once read.
                for (String id : List.of("opus", "fable", "sonnet", "haiku", "claude-fable-5-1", "claude-opus-5-5",
                        "claude-opus-5", "claude-sonnet-5")) choices.add(new Choice(id, id));
            }
            case ANTHROPIC -> {
                // The API's own list replaces these once a session has read it (Refresh in the session dialog).
                for (String id : List.of(com.sodol.ucai.anthropic.AnthropicConfig.DEFAULT_MODEL, "claude-opus-5-5",
                        "claude-sonnet-5-5", "claude-haiku-5-5")) choices.add(new Choice(id, id));
            }
            case QWEN -> {
                for (String id : List.of(QwenConfig.DEFAULT_MODEL, "qwen3.8-flash", "qwen3.7-plus"))
                    choices.add(new Choice(id, id));
            }
        }
        return choices;
    }

    /** Normalizes an agent's native listing. A response without usable models keeps the fallback. */
    public static List<Choice> parse(AgentType type, JsonNode response) {
        if (response == null || response.isMissingNode() || response.isNull()) return fallback(type);
        List<Choice> choices = new ArrayList<>();
        choices.add(new Choice(DEFAULT, defaultLabel(type)));
        switch (type) {
            case CODEX -> {
                for (JsonNode model : response.path("data")) {
                    if (model.path("hidden").asBoolean(false)) continue;
                    String id = text(model, "model", "id");
                    if (id.isEmpty()) continue;
                    // Whatever the model advertises is what it accepts; filtering against a fixed
                    // list would both hide valid levels and keep offering rejected ones.
                    List<String> efforts = new ArrayList<>();
                    efforts.add(DEFAULT);
                    for (JsonNode option : model.path("supportedReasoningEfforts")) {
                        String effort = option.isTextual() ? option.textValue() : option.path("reasoningEffort").asText("");
                        if (!effort.isEmpty() && !efforts.contains(effort)) efforts.add(effort);
                    }
                    // Only the default left means nothing was advertised; fall back to the full list.
                    choices.add(new Choice(id, label(model, id), model.path("description").asText(""),
                            model.path("defaultReasoningEffort").asText(""),
                            efforts.size() > 1 ? List.copyOf(efforts) : List.of()));
                }
            }
            case CLAUDE -> {
                // The CLI reports its catalogue under models, each entry naming the model in value
                // ({value, resolvedModel, displayName, description, supportsEffort, supportedEffortLevels});
                // data and the other id fields are accepted for forward compatibility.
                JsonNode list = response.path("models").isArray() ? response.path("models") : response.path("data");
                for (JsonNode model : list) {
                    String id = model.isTextual() ? model.textValue() : text(model, "value", "model", "id", "name");
                    if (id.isEmpty()) continue;
                    if (model.isTextual()) { choices.add(new Choice(id, id)); continue; }
                    String description = model.path("description").asText("");
                    String resolved = text(model, "resolvedModel");
                    // An alias names what it runs today, so a picker shows "fable" is still Fable 5.1.
                    if (!resolved.isEmpty() && !resolved.equals(id))
                        description = resolved + (description.isEmpty() ? "" : " · " + description);
                    List<String> efforts = claudeEfforts(model);
                    // The CLI's own "default" entry is UCAI's empty choice, which never passes --model.
                    if (id.equals("default")) choices.set(0, new Choice(DEFAULT, defaultLabel(type), description, "", efforts));
                    else choices.add(new Choice(id, label(model, id), description, "", efforts));
                }
            }
            case ANTHROPIC -> {
                // GET /v1/models: each model names the effort levels it supports and its context window.
                for (JsonNode model : response.path("data")) {
                    String id = text(model, "id");
                    if (id.isEmpty() || "retired".equals(model.path("lifecycle").asText())) continue;
                    List<String> efforts = new ArrayList<>();
                    efforts.add(DEFAULT);
                    JsonNode effort = model.path("capabilities").path("effort");
                    if (effort.path("supported").asBoolean(false))
                        for (String level : List.of("low", "medium", "high", "xhigh", "max"))
                            if (effort.path(level).path("supported").asBoolean(false)) efforts.add(level);
                    String description = model.path("max_input_tokens").asLong(0) > 0
                            ? "context " + TranscriptMeta.tokens(model.path("max_input_tokens").asLong()) + " tokens" : "";
                    if ("deprecated".equals(model.path("lifecycle").asText())) description += (description.isEmpty() ? "" : ", ") + "deprecated";
                    choices.add(new Choice(id, label(model, id), description, "", efforts.size() > 1 ? List.copyOf(efforts) : List.of()));
                }
            }
            case QWEN -> {
                for (JsonNode model : response.path("data")) {
                    String id = model.isTextual() ? model.textValue() : text(model, "id", "model");
                    if (!id.isEmpty()) choices.add(new Choice(id, id));
                }
            }
        }
        return choices.size() == 1 ? fallback(type) : choices;
    }

    /**
     * Effort levels one Claude Code model accepts: its named levels; the full list when it supports
     * effort without naming them; only the default when it supports none (the listing leaves
     * supportsEffort out for those, as for Haiku 4.5).
     */
    private static List<String> claudeEfforts(JsonNode model) {
        List<String> efforts = new ArrayList<>();
        efforts.add(DEFAULT);
        for (JsonNode level : model.path("supportedEffortLevels"))
            if (level.isTextual() && !level.textValue().isEmpty() && !efforts.contains(level.textValue())) efforts.add(level.textValue());
        if (efforts.size() > 1) return List.copyOf(efforts);
        return model.path("supportsEffort").asBoolean(false) ? List.of() : List.of(DEFAULT);
    }

    private static String label(JsonNode model, String id) {
        String name = text(model, "displayName", "display_name", "name");
        return name.isEmpty() ? id : name.equals(id) ? id : name + " (" + id + ")";
    }

    private static String text(JsonNode model, String... fields) {
        for (String field : fields) {
            String value = model.path(field).asText("").trim();
            if (!value.isEmpty()) return value;
        }
        return "";
    }
}
