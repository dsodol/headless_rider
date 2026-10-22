package com.sodol.ucai.project;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** A consistent database snapshot used by the project browser and default resolution. */
public final class ProjectCatalog {
    public final Map<UUID, Project> projects;
    public final Map<String, String> systemPrompts;
    public final Map<String, String> initialPrompts;
    public final long promptRevision;

    public ProjectCatalog(Map<UUID, Project> projects, Map<String, String> systemPrompts, long promptRevision) {
        this(projects, systemPrompts, Map.of(), promptRevision);
    }

    public ProjectCatalog(Map<UUID, Project> projects, Map<String, String> systemPrompts,
                          Map<String, String> initialPrompts, long promptRevision) {
        this.projects = Collections.unmodifiableMap(new LinkedHashMap<>(projects));
        this.systemPrompts = Collections.unmodifiableMap(new LinkedHashMap<>(systemPrompts));
        this.initialPrompts = Collections.unmodifiableMap(new LinkedHashMap<>(initialPrompts));
        this.promptRevision = promptRevision;
    }

    public static ProjectCatalog empty() {
        return new ProjectCatalog(Map.of(), Map.of(), 0);
    }

    public ProjectCatalog with(Project project) {
        Map<UUID, Project> updated = new LinkedHashMap<>(projects);
        updated.put(project.id, project);
        return new ProjectCatalog(updated, systemPrompts, initialPrompts, promptRevision);
    }

    public List<Project> lineage(UUID id) {
        List<Project> result = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        while (id != null) {
            if (!seen.add(id)) throw new IllegalArgumentException("A project cannot be its own ancestor.");
            Project project = projects.get(id);
            if (project == null) throw new IllegalArgumentException("Parent project no longer exists.");
            result.add(0, project);
            id = project.parentId;
        }
        return result;
    }

    public ProjectDefaults effective(UUID id) {
        ProjectDefaults result = ProjectDefaults.empty();
        for (Project project : lineage(id)) result.overlay(project.defaults);
        return result;
    }

    public boolean isArchived(UUID id) {
        for (Project project : lineage(id)) if (project.archived) return true;
        return false;
    }

    public boolean isWithin(UUID id, UUID ancestor) {
        for (Project project : lineage(id)) if (project.id.equals(ancestor)) return true;
        return false;
    }

    public String displayPath(UUID id) {
        List<String> names = new ArrayList<>();
        for (Project project : lineage(id)) names.add(project.name);
        return String.join(" / ", names);
    }

    public void validate() {
        Set<String> siblingNames = new HashSet<>();
        for (Project project : projects.values()) {
            project.normalize();
            String siblingKey = String.valueOf(project.parentId) + ":" + project.name.toLowerCase(Locale.ROOT);
            if (!siblingNames.add(siblingKey)) {
                throw new IllegalArgumentException("A project named '" + project.name + "' already exists under that parent.");
            }
            ProjectDefaults effective = effective(project.id);
            com.sodol.ucai.codex.CodexConfig.from(this, project.id).validate();
            com.sodol.ucai.claude.ClaudeConfig.from(this, project.id).validate();
            com.sodol.ucai.anthropic.AnthropicConfig.from(this, project.id).validate();
            com.sodol.ucai.qwen.QwenConfig.from(this, project.id).validate();
            for (PromptType type : PromptType.values()) {
                String name = type.selection(effective);
                if (!name.isEmpty() && resolvePrompt(project.id, type, name, type.source(effective)) == null) {
                    throw new IllegalArgumentException("Project '" + project.name + "' selects a missing "
                            + type.label.toLowerCase(Locale.ROOT) + " prompt. Choose another default or None.");
                }
            }
        }
    }

    public record Prompt(String source, String name, String body) { }

    public Map<String, String> globalPrompts(PromptType type) {
        return switch (type) { case SYSTEM -> systemPrompts; case INITIAL -> initialPrompts; };
    }

    /** Global, ancestor and own libraries are additive. A repeated name never hides another source. */
    public Map<String, Prompt> availablePrompts(UUID id, PromptType type) {
        List<Prompt> prompts = new ArrayList<>();
        for (var entry : globalPrompts(type).entrySet())
            prompts.add(new Prompt("global", entry.getKey(), entry.getValue()));
        for (Project project : lineage(id)) {
            Map<String, String> local = type.library(project.defaults);
            if (local != null) for (var entry : local.entrySet())
                prompts.add(new Prompt(project.id.toString(), entry.getKey(), entry.getValue()));
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Prompt prompt : prompts) counts.merge(prompt.name(), 1, Integer::sum);
        Map<String, Prompt> result = new LinkedHashMap<>();
        // Reserve plain unique names before adding qualified duplicate names.
        Set<String> reserved = new HashSet<>();
        for (Prompt prompt : prompts) if (counts.get(prompt.name()) == 1) reserved.add(prompt.name());
        for (Prompt prompt : prompts) {
            String label = prompt.name();
            if (counts.get(label) > 1) {
                String source = prompt.source().equals("global") ? "Global" : "Project: " + displayPath(UUID.fromString(prompt.source()));
                String base = label + " [" + source + "]";
                label = base;
                int suffix = 2;
                while (reserved.contains(label) || result.containsKey(label)) label = base + " (" + suffix++ + ")";
            }
            result.put(label, prompt);
        }
        return result;
    }

    public Map<String, String> promptBodies(UUID id, PromptType type) {
        Map<String, String> result = new LinkedHashMap<>();
        for (var entry : availablePrompts(id, type).entrySet()) result.put(entry.getKey(), entry.getValue().body());
        return result;
    }

    public Prompt resolvePrompt(UUID id, PromptType type, String name, String source) {
        if (name == null || name.isEmpty()) return null;
        if (source != null) {
            for (Prompt prompt : availablePrompts(id, type).values())
                if (prompt.source().equals(source) && prompt.name().equals(name)) return prompt;
            return null;
        }
        // Existing selections used global system names and the nearest initial library.
        if (type == PromptType.INITIAL) {
            List<Project> ancestry = lineage(id);
            for (int index = ancestry.size() - 1; index >= 0; index--) {
                Project project = ancestry.get(index);
                Map<String, String> library = type.library(project.defaults);
                if (library != null && library.containsKey(name))
                    return new Prompt(project.id.toString(), name, library.get(name));
            }
        }
        String body = globalPrompts(type).get(name);
        return body == null ? null : new Prompt("global", name, body);
    }

    public String promptKey(UUID id, PromptType type, String name, String source) {
        Prompt selected = resolvePrompt(id, type, name, source);
        if (selected == null) return name == null ? "" : name;
        for (var entry : availablePrompts(id, type).entrySet())
            if (entry.getValue().source().equals(selected.source()) && entry.getValue().name().equals(selected.name()))
                return entry.getKey();
        throw new IllegalStateException("Resolved prompt is missing from the available library.");
    }

    /** Rename maps relate original names directly to final names; an empty target means deleted. */
    public static String renamed(String name, Map<String, String> renames) {
        return renames.getOrDefault(name, name);
    }
}
