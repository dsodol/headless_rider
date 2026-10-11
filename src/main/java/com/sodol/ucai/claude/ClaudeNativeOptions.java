package com.sodol.ucai.claude;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.subapps.headless_rider.ClaudeCodeOptions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Serializable access to HR's extensible native argument, initialize and environment options. */
public final class ClaudeNativeOptions {
    public ObjectNode arguments;
    public ObjectNode initialize;
    public ObjectNode environment;
    public long controlTimeoutMs = 60000;
    public int maxLineBytes = 16 * 1024 * 1024;
    public int eventQueueSize = 4096;
    public int writeQueueSize = 256;

    private static final Set<String> OWNED_ARGUMENTS = Set.of("session-id", "resume", "continue", "fork-session",
            "resume-session-at", "resume-drops-turn", "no-session-persistence", "session-mirror",
            "model", "effort", "permission-mode", "tools", "allowedTools", "allowed-tools", "disallowedTools", "disallowed-tools",
            "setting-sources", "settings", "mcp-config", "strict-mcp-config", "add-dir", "debug",
            "system-prompt", "system-prompt-file", "append-system-prompt", "append-system-prompt-file",
            "dangerously-load-development-channels");
    private static final Set<String> OWNED_INITIALIZE = Set.of("systemPrompt", "appendSystemPrompt", "sdkMcpServers",
            "supportedDialogKinds", "hooks");
    private static final Set<String> OWNED_ENVIRONMENT = Set.of("CLAUDE_CONFIG_DIR", "PWD", "CLAUDECODE", "CLAUDE_CODE_ENTRYPOINT");

    public void validate() { apply(new ClaudeCodeOptions()); }

    public void apply(ClaudeCodeOptions options) {
        options.controlTimeout(Duration.ofMillis(controlTimeoutMs)).maxLineBytes(maxLineBytes).queueLimits(eventQueueSize, writeQueueSize);
        if (arguments != null) for (var entry : arguments.properties()) {
            String name = entry.getKey();
            if (OWNED_ARGUMENTS.contains(name))
                throw new IllegalArgumentException("Use UCAI's dedicated controls for --" + name + "; conversation identity is managed by UCAI.");
            JsonNode value = entry.getValue();
            if (value.isNull()) options.option(name, null);
            else if (value.isBoolean()) options.flag(name, value.booleanValue());
            else if (value.isTextual() || value.isNumber()) options.option(name, value.asText());
            else if (value.isArray()) {
                List<String> values = new ArrayList<>();
                for (JsonNode item : value) {
                    if (!item.isTextual()) throw new IllegalArgumentException("Repeated native options must be strings: " + name);
                    values.add(item.textValue());
                }
                options.repeat(name, values);
            } else throw new IllegalArgumentException("Native argument must be a string, number, boolean or string list: " + name);
        }
        if (initialize != null) for (var entry : initialize.properties()) {
            if (OWNED_INITIALIZE.contains(entry.getKey()))
                throw new IllegalArgumentException("UCAI manages the native initialize field " + entry.getKey() + ".");
            options.initialize(entry.getKey(), entry.getValue().isNull() ? null : entry.getValue());
        }
        if (environment != null) for (var entry : environment.properties()) {
            if (OWNED_ENVIRONMENT.contains(entry.getKey().toUpperCase(java.util.Locale.ROOT)))
                throw new IllegalArgumentException("Use the agent home/workspace settings for " + entry.getKey() + ".");
            JsonNode value = entry.getValue();
            if (!value.isNull() && !value.isTextual()) throw new IllegalArgumentException("Environment values must be strings or null.");
            options.environment(entry.getKey(), value.isNull() ? null : value.textValue());
        }
    }
}
