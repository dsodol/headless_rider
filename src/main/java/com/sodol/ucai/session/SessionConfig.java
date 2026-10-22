package com.sodol.ucai.session;

import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.project.ProjectDefaults;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Common creation-time defaults; native settings belong to each agent's configuration. */
public class SessionConfig {
    public String model = "";
    public String effort = "";
    public boolean developmentTools = true;
    public boolean mcpEnabled = true;
    public boolean autoApproveMcpTools = true;
    public boolean mcpDesktopTools = true;
    public boolean disableShellTools = true;
    public String instructions = "";
    public String systemPromptName = "";
    public String systemPrompt = "";
    public String systemPromptMode = "replace";
    /** null inherits application home; empty inherits the native environment. */
    public String agentHome;
    public int mcpPort;
    public String initialPromptName = "";
    public String initialPrompt = "";
    public Map<String, String> systemPrompts = new LinkedHashMap<>();
    public Map<String, String> initialPrompts = new LinkedHashMap<>();
    public List<String> mcpDirectories = new ArrayList<>();

    public void applyDefaults(ProjectCatalog catalog, UUID projectId) {
        ProjectDefaults defaults = catalog.effective(projectId);
        model = defaults.model;
        instructions = defaults.instructions;
        systemPrompts = catalog.promptBodies(projectId, com.sodol.ucai.project.PromptType.SYSTEM);
        systemPromptName = catalog.promptKey(projectId, com.sodol.ucai.project.PromptType.SYSTEM,
                defaults.systemPrompt, defaults.systemPromptSource);
        systemPrompt = systemPrompts.getOrDefault(systemPromptName, "");
        initialPrompts = catalog.promptBodies(projectId, com.sodol.ucai.project.PromptType.INITIAL);
        initialPromptName = catalog.promptKey(projectId, com.sodol.ucai.project.PromptType.INITIAL,
                defaults.initialPrompt, defaults.initialPromptSource);
        initialPrompt = initialPrompts.getOrDefault(initialPromptName, "");
        mcpDirectories = new ArrayList<>(defaults.mcpDirectories);
        var overrides = switch (AgentType.of(this)) {
            case CODEX -> defaults.codex;
            case CODEX_TERMINAL -> defaults.codexTerminal;
            case CLAUDE -> defaults.claude;
            case ANTHROPIC -> defaults.anthropic;
            case QWEN -> defaults.qwen;
        };
        if (overrides != null) {
            try { new com.fasterxml.jackson.databind.ObjectMapper().readerForUpdating(this).readValue(overrides); }
            catch (java.io.IOException error) { throw new IllegalArgumentException("Invalid agent defaults: " + error.getMessage(), error); }
        }
    }

    public void validate() {
        if (model == null || effort == null || instructions == null || systemPromptName == null
                || systemPrompt == null || initialPromptName == null || initialPrompt == null
                || systemPrompts == null || initialPrompts == null || mcpDirectories == null)
            throw new IllegalArgumentException("Session settings use empty values, not null.");
        if (systemPromptMode == null || !List.of("none", "append", "replace").contains(systemPromptMode))
            throw new IllegalArgumentException("Choose None, Append or Replace for the system prompt.");
        if (agentHome != null && !agentHome.isBlank() && !Path.of(agentHome).isAbsolute())
            throw new IllegalArgumentException("Agent home must be an absolute path.");
        if (mcpPort < 0 || mcpPort > 65535) throw new IllegalArgumentException("MCP port must be 0 (automatic) or 1–65535.");
        for (var library : List.of(systemPrompts, initialPrompts)) for (var entry : library.entrySet())
            if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null)
                throw new IllegalArgumentException("Prompts need a name and a string body.");
        for (String directory : mcpDirectories)
            if (directory == null || directory.isBlank() || !Path.of(directory).isAbsolute())
                throw new IllegalArgumentException("MCP directories must be absolute paths.");
    }
}
