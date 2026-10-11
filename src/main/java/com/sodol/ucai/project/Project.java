package com.sodol.ucai.project;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class Project {
    public UUID id = UUID.randomUUID();
    public UUID parentId;
    public String name = "";
    public String description = "";
    public String primaryDirectory;
    public boolean archived;
    public int nextSessionNumber = 1;
    public long revision;
    public ProjectDefaults defaults = new ProjectDefaults();

    public Project copy() {
        Project result = new Project();
        result.id = id;
        result.parentId = parentId;
        result.name = name;
        result.description = description;
        result.primaryDirectory = primaryDirectory;
        result.archived = archived;
        result.nextSessionNumber = nextSessionNumber;
        result.revision = revision;
        result.defaults = defaults == null ? null : defaults.copy();
        return result;
    }

    public void normalize() {
        if (id == null) throw new IllegalArgumentException("Project ID is required.");
        name = name == null ? "" : name.trim();
        if (name.isEmpty()) throw new IllegalArgumentException("Project name is required.");
        description = description == null ? "" : description;
        primaryDirectory = normalizeDirectory(primaryDirectory);
        if (nextSessionNumber < 1) throw new IllegalArgumentException("Next session number must be positive.");
        if (defaults == null) throw new IllegalArgumentException("Project defaults are required.");
        if (defaults.model != null) defaults.model = defaults.model.trim();
        if (defaults.systemPrompt != null) defaults.systemPrompt = defaults.systemPrompt.trim();
        if (defaults.initialPrompt != null) defaults.initialPrompt = defaults.initialPrompt.trim();
        for (PromptType type : PromptType.values()) {
            Map<String, String> library = type.library(defaults);
            if (library == null) continue;
            LinkedHashMap<String, String> prompts = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : library.entrySet()) {
                String key = entry.getKey() == null ? "" : entry.getKey().trim();
                if (key.isEmpty() || entry.getValue() == null || entry.getValue().isBlank()) {
                    throw new IllegalArgumentException(type.label + " prompts need a name and body.");
                }
                if (prompts.put(key, entry.getValue()) != null) {
                    throw new IllegalArgumentException("Duplicate " + type.label.toLowerCase(Locale.ROOT) + " prompt: " + key);
                }
            }
            switch (type) {
                case SYSTEM -> defaults.systemPrompts = prompts;
                case INITIAL -> defaults.initialPrompts = prompts;
            }
        }
        if (defaults.mcpDirectories != null) {
            Set<String> seen = new LinkedHashSet<>();
            ArrayList<String> paths = new ArrayList<>();
            for (String value : defaults.mcpDirectories) {
                String path = normalizeDirectory(value);
                if (path != null && seen.add(path.toLowerCase(Locale.ROOT))) paths.add(path);
            }
            defaults.mcpDirectories = paths;
        }
    }

    public static String normalizeDirectory(String value) {
        if (value == null || value.isBlank()) return null;
        Path path = Path.of(value.trim()).normalize();
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException("Directory must be an absolute path: " + value);
        }
        // The directory may be temporarily unavailable; saving never creates or changes it.
        return path.toString();
    }
}
