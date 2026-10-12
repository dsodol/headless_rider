package com.sodol.ucai.session;

import com.fasterxml.jackson.databind.JsonNode;

/** Immutable evidence captured for a message, independent of later session settings. */
public record ModelState(String model, String effort, boolean modelRequested, boolean effortRequested) {
    public static final ModelState UNKNOWN = new ModelState("unknown", "unknown", false, false);

    public static ModelState requested(String model, String effort) {
        return new ModelState(defaultValue(model), defaultValue(effort), true, true);
    }

    public ModelState model(JsonNode value, boolean requested) {
        if (!value.isTextual() || value.asText().isBlank() || value.asText().startsWith("<")) return this;
        String name = value.asText();
        if (requested && name.equals(model) && !modelRequested) return this;
        return new ModelState(name, effort, requested, effortRequested);
    }

    /** Missing means no update; explicit null/empty means the native default. */
    public ModelState effort(JsonNode value, boolean requested) {
        if (value.isMissingNode()) return this;
        String name = defaultValue(value.asText(""));
        if (requested && name.equals(effort) && !effortRequested) return this;
        return new ModelState(model, name, modelRequested, requested);
    }

    public String footer() { return footer(java.util.Map.of()); }

    /**
     * The effort is named plainly, as the level the message ran at: how that level was arrived at
     * is provenance the reader cannot act on. "default" only records that no effort was pinned,
     * which says nothing about how the model actually ran, so when the model catalogue advertises
     * the level it falls back to, that level is named instead; an unknown model keeps the bare
     * word rather than inventing a level.
     *
     * @param modelDefaults model id to its advertised default effort, from model/list
     */
    public String footer(java.util.Map<String, String> modelDefaults) {
        String shown = effort;
        if ("default".equals(effort)) {
            String resolved = modelDefaults.get(model);
            if (resolved != null && !resolved.isBlank()) shown = resolved;
        }
        return " | model " + model + (modelRequested ? " (requested)" : "") + " | effort " + shown;
    }

    private static String defaultValue(String value) {
        return value == null || value.isBlank() ? "default" : value.trim();
    }
}
