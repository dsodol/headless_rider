package com.sodol.ucai.project;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Scalar null values inherit; empty selections clear defaults. Library maps contain only owned prompts. */
public final class ProjectDefaults {
    public String model;
    public String instructions;
    public String systemPrompt;
    /** global or a project UUID; null preserves legacy name resolution. */
    public String systemPromptSource;
    /** Prompts owned by this project; global prompts remain available separately. */
    public Map<String, String> systemPrompts;
    public Map<String, String> initialPrompts;
    public String initialPrompt;
    public String initialPromptSource;
    public List<String> mcpDirectories;
    /** null inherits the parent's agent defaults; {} explicitly clears them. */
    public com.fasterxml.jackson.databind.node.ObjectNode codex;
    /** Separate from codex: the terminal agent has its own configuration shape. */
    public com.fasterxml.jackson.databind.node.ObjectNode codexTerminal;
    public com.fasterxml.jackson.databind.node.ObjectNode claude;
    /** The Anthropic Messages API agent, separate from claude: the Claude Code agent has its own shape. */
    public com.fasterxml.jackson.databind.node.ObjectNode anthropic;
    public com.fasterxml.jackson.databind.node.ObjectNode qwen;

    public ProjectDefaults copy() {
        ProjectDefaults result = new ProjectDefaults();
        result.model = model;
        result.instructions = instructions;
        result.systemPrompt = systemPrompt;
        result.systemPromptSource = systemPromptSource;
        result.systemPrompts = systemPrompts == null ? null : new LinkedHashMap<>(systemPrompts);
        result.initialPrompts = initialPrompts == null ? null : new LinkedHashMap<>(initialPrompts);
        result.initialPrompt = initialPrompt;
        result.initialPromptSource = initialPromptSource;
        result.mcpDirectories = mcpDirectories == null ? null : new ArrayList<>(mcpDirectories);
        result.codex = codex == null ? null : codex.deepCopy();
        result.codexTerminal = codexTerminal == null ? null : codexTerminal.deepCopy();
        result.claude = claude == null ? null : claude.deepCopy();
        result.anthropic = anthropic == null ? null : anthropic.deepCopy();
        result.qwen = qwen == null ? null : qwen.deepCopy();
        return result;
    }

    public static ProjectDefaults empty() {
        ProjectDefaults result = new ProjectDefaults();
        result.model = "";
        result.instructions = "";
        result.systemPrompt = "";
        result.systemPrompts = new LinkedHashMap<>();
        result.initialPrompts = new LinkedHashMap<>();
        result.initialPrompt = "";
        result.mcpDirectories = new ArrayList<>();
        result.codex = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        result.codexTerminal = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        result.claude = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        result.anthropic = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        result.qwen = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        return result;
    }

    public void overlay(ProjectDefaults local) {
        if (local.model != null) model = local.model;
        if (local.instructions != null) instructions = local.instructions;
        if (local.systemPrompt != null) {
            systemPrompt = local.systemPrompt;
            systemPromptSource = local.systemPromptSource;
        }
        if (local.systemPrompts != null) systemPrompts = new LinkedHashMap<>(local.systemPrompts);
        if (local.initialPrompts != null) initialPrompts = new LinkedHashMap<>(local.initialPrompts);
        if (local.initialPrompt != null) {
            initialPrompt = local.initialPrompt;
            initialPromptSource = local.initialPromptSource;
        }
        if (local.mcpDirectories != null) mcpDirectories = new ArrayList<>(local.mcpDirectories);
        if (local.codex != null) codex = local.codex.deepCopy();
        if (local.codexTerminal != null) codexTerminal = local.codexTerminal.deepCopy();
        if (local.claude != null) claude = local.claude.deepCopy();
        if (local.anthropic != null) anthropic = local.anthropic.deepCopy();
        if (local.qwen != null) qwen = local.qwen.deepCopy();
    }
}
