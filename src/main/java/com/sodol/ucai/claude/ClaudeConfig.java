package com.sodol.ucai.claude;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.subapps.headless_rider.ClaudeCodeOptions;
import com.sodol.japp.subapps.headless_rider.CcBuiltinTools;
import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.session.SessionConfig;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** HR CC UI defaults, with explicit native overrides retained per session. */
public final class ClaudeConfig extends SessionConfig {
    public String permissionMode = "acceptEdits";
    public List<String> tools = new ArrayList<>(CcBuiltinTools.DEFAULT);
    public List<String> allowedTools;
    public List<String> disallowedTools;
    public List<String> settingSources;
    public ObjectNode settings;
    public boolean autoApproveSelectedTools = true;
    public boolean strictMcpConfig = true;
    public boolean debug;
    public boolean channelEnabled = true;
    public List<String> additionalDirectories = new ArrayList<>();
    public ObjectNode mcpServers;
    public ClaudeNativeOptions nativeOptions = new ClaudeNativeOptions();

    public static ClaudeConfig from(ProjectCatalog catalog, UUID project) {
        ClaudeConfig config = new ClaudeConfig();
        config.applyDefaults(catalog, project);
        return config;
    }

    @Override public void validate() {
        super.validate();
        if (permissionMode == null || !List.of("", "default", "acceptEdits", "plan", "dontAsk", "bypassPermissions", "auto").contains(permissionMode))
            throw new IllegalArgumentException("Unsupported Claude permission mode.");
        // low/medium/high/xhigh/max today, per-model and growing; adaptive is a thinking mode.
        if ("adaptive".equals(effort)) throw new IllegalArgumentException("adaptive is a thinking mode, not an effort level.");
        if (effort.isBlank() != effort.isEmpty())
            throw new IllegalArgumentException("Claude effort is a level name or empty for the model default.");
        for (List<String> values : java.util.Arrays.asList(tools, allowedTools, disallowedTools, settingSources))
            if (values != null && values.stream().anyMatch(value -> value == null || value.isBlank()))
                throw new IllegalArgumentException("Native option lists must contain nonblank strings; an empty list is explicit.");
        if (settingSources != null && !List.of("user", "project", "local").containsAll(settingSources))
            throw new IllegalArgumentException("Setting sources must be user, project or local.");
        if (additionalDirectories == null || nativeOptions == null)
            throw new IllegalArgumentException("Native directories and options are required.");
        for (String directory : additionalDirectories)
            if (directory == null || directory.isBlank() || !Path.of(directory).isAbsolute())
                throw new IllegalArgumentException("Native additional directories must be absolute paths.");
        if (mcpServers != null && (mcpServers.has("ucai") || mcpServers.has("hr-channel")))
            throw new IllegalArgumentException("ucai and hr-channel are managed by UCAI; use the MCP controls.");
        nativeOptions.validate();
    }

    /** The hr-channel server runs only when UCAI Options allow it and this session has MCP and its channel on. */
    public boolean usesChannel(boolean channelServer) { return channelServer && mcpEnabled && channelEnabled; }

    private List<String> effectiveDisallowedTools() {
        if (!disableShellTools) return disallowedTools;
        List<String> blocked = new ArrayList<>(disallowedTools == null ? List.of() : disallowedTools);
        for (String tool : List.of("Bash", "BashOutput", "KillShell"))
            if (!blocked.contains(tool)) blocked.add(tool);
        return blocked;
    }

    public List<String> effectiveAllowedTools() {
        List<String> approved = new ArrayList<>(allowedTools == null ? List.of() : allowedTools);
        if (autoApproveSelectedTools && tools != null)
            for (String tool : tools) if (!approved.contains(tool)) approved.add(tool);
        if (mcpEnabled && autoApproveMcpTools && !approved.contains("mcp__ucai__*")) approved.add("mcp__ucai__*");
        if (disableShellTools) approved.removeAll(List.of("Bash", "BashOutput", "KillShell"));
        return approved.isEmpty() && allowedTools == null ? null : approved;
    }

    public ClaudeCodeOptions options(Path directory) {
        validate();
        ClaudeCodeOptions options = new ClaudeCodeOptions();
        nativeOptions.apply(options);
        // No partial messages: a reply arrives as one assistant message, instead of a journalled
        // event per token that buries the saved conversation. No replayed user messages and no
        // transcript mirror either: both resend messages already exchanged, saving each one twice.
        options.directory(directory).model(model).effort(effort)
                .permissionMode(permissionMode.isEmpty() ? null : permissionMode)
                .tools(tools).allowedTools(effectiveAllowedTools()).disallowedTools(effectiveDisallowedTools())
                .settingSources(settingSources).settings(settings).strictMcpConfig(strictMcpConfig).flag("debug", debug)
                .additionalDirectories(additionalDirectories.stream().map(Path::of).toList());
        // An empty config is intentional: strict mode with MCP off must not inherit other servers.
        options.mcpServers(mcpServers == null ? new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode() : mcpServers);
        if ("replace".equals(systemPromptMode) && !systemPrompt.isEmpty()) options.systemPrompt(systemPrompt);
        String appended = "append".equals(systemPromptMode) ? systemPrompt : "";
        if (!instructions.isEmpty()) appended += (appended.isEmpty() ? "" : "\n\n") + instructions;
        if (!appended.isEmpty()) options.appendSystemPrompt(appended);
        return options;
    }
}
