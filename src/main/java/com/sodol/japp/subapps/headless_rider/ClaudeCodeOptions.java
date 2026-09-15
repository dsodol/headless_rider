package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Launch configuration for {@link ClaudeCodeClient}. Unset options inherit Claude's
 * native defaults, including its system prompt, model, tools and setting sources.
 * Configure before opening a client; open takes a defensive snapshot.
 */
public final class ClaudeCodeOptions {
    private static final Set<String> TRANSPORT_FLAGS = Set.of(
            "print", "p", "input-format", "output-format", "verbose", "permission-prompt-tool");
    private List<String> executable = List.of("claude");
    private Path directory;
    private ObjectNode sandbox;
    private final Map<String, List<String>> arguments = new LinkedHashMap<>();
    private final Map<String, String> environment = new LinkedHashMap<>();
    private final ObjectNode initialize = ClaudeCodeClient.object();
    private final Map<String, ClaudeCodeClient.Handler> handlers = new LinkedHashMap<>();
    private final Map<String, ClaudeCodeClient.Handler> hookHandlers = new LinkedHashMap<>();
    private final Map<String, ClaudeCodeClient.Handler> mcpHandlers = new LinkedHashMap<>();
    private String permissionPromptTool;
    private Duration controlTimeout = Duration.ofSeconds(60);
    private int maxLineBytes = 16 * 1024 * 1024;
    private int eventQueueSize = 4096;
    private int writeQueueSize = 256;

    public ClaudeCodeOptions() { }
    private ClaudeCodeOptions(ClaudeCodeOptions from) {
        executable = List.copyOf(from.executable);
        directory = from.directory;
        sandbox = from.sandbox == null ? null : from.sandbox.deepCopy();
        for (var entry : from.arguments.entrySet())
            arguments.put(entry.getKey(), new ArrayList<>(entry.getValue()));
        environment.putAll(from.environment);
        initialize.setAll(from.initialize.deepCopy());
        handlers.putAll(from.handlers);
        hookHandlers.putAll(from.hookHandlers);
        mcpHandlers.putAll(from.mcpHandlers);
        permissionPromptTool = from.permissionPromptTool;
        controlTimeout = from.controlTimeout;
        maxLineBytes = from.maxLineBytes;
        eventQueueSize = from.eventQueueSize;
        writeQueueSize = from.writeQueueSize;
    }

    /** Native executable, or explicit runtime + CLI script. Never passed to a shell. */
    public ClaudeCodeOptions executable(List<String> value) {
        if (value == null || value.isEmpty() || value.stream().anyMatch(String::isBlank))
            throw new IllegalArgumentException("Executable command is required");
        executable = List.copyOf(value);
        return this;
    }
    public ClaudeCodeOptions directory(Path value) { directory = value; return this; }
    /** Null removes an inherited environment variable in the child only. */
    public ClaudeCodeOptions environment(String key, String value) {
        environment.put(Objects.requireNonNull(key), value); return this;
    }
    /** Native flag name without --. Null removes the override; empty string is explicit. */
    public ClaudeCodeOptions option(String name, String value) {
        checkFlag(name);
        if (value == null) arguments.remove(name);
        else arguments.put(name, new ArrayList<>(List.of(value)));
        return this;
    }
    /** Native boolean flag. False removes the flag, restoring native behavior. */
    public ClaudeCodeOptions flag(String name, boolean enabled) {
        checkFlag(name);
        if (enabled) {
            List<String> values = new ArrayList<>();
            values.add(null);
            arguments.put(name, values);
        } else arguments.remove(name);
        return this;
    }
    /** Repeated native option, e.g. plugin-dir, plugin-url, add-dir or mcp-config. */
    public ClaudeCodeOptions repeat(String name, List<String> values) {
        checkFlag(name);
        if (values == null) arguments.remove(name);
        else arguments.put(name, new ArrayList<>(values));
        return this;
    }
    private static void checkFlag(String name) {
        if (name == null || !name.matches("[a-zA-Z][a-zA-Z0-9-]*") || TRANSPORT_FLAGS.contains(name))
            throw new IllegalArgumentException("Invalid or reserved transport option: " + name);
    }
    /** Extensible native initialize field; exact wire spelling and JSON types are retained. */
    public ClaudeCodeOptions initialize(String name, JsonNode value) {
        if ("subtype".equals(name) || "hooks".equals(name) || "sdkMcpServers".equals(name))
            throw new IllegalArgumentException("Use the dedicated registration method for " + name);
        if (value == null) initialize.remove(name);
        else initialize.set(name, value.deepCopy());
        return this;
    }
    public ClaudeCodeOptions model(String value) { return option("model", nativeDefault(value)); }
    public ClaudeCodeOptions permissionMode(String value) { return option("permission-mode", value); }
    public ClaudeCodeOptions effort(String value) { return option("effort", nativeDefault(value)); }
    private static String nativeDefault(String value) {
        return value == null || value.isBlank() || value.equals("default") ? null : value;
    }
    public ClaudeCodeOptions tools(List<String> value) { return option("tools", joined(value)); }
    public ClaudeCodeOptions allowedTools(List<String> value) { return option("allowedTools", joined(value)); }
    public ClaudeCodeOptions disallowedTools(List<String> value) { return option("disallowedTools", joined(value)); }
    public ClaudeCodeOptions settingSources(List<String> value) { return option("setting-sources", joined(value)); }
    private static String joined(List<String> values) { return values == null ? null : String.join(",", values); }
    public ClaudeCodeOptions settings(JsonNode value) { return option("settings", value == null ? null : value.toString()); }
    public ClaudeCodeOptions additionalDirectories(List<Path> value) {
        return repeat("add-dir", value == null ? null : value.stream().map(Path::toString).toList());
    }
    public ClaudeCodeOptions mcpServers(ObjectNode value) {
        ObjectNode config = ClaudeCodeClient.object();
        if (value != null) config.set("mcpServers", value.deepCopy());
        return option("mcp-config", value == null ? null : config.toString());
    }
    public ClaudeCodeOptions strictMcpConfig(boolean value) { return flag("strict-mcp-config", value); }
    public ClaudeCodeOptions sessionId(String value) { return option("session-id", value); }
    public ClaudeCodeOptions resume(String value) { return option("resume", value); }
    public ClaudeCodeOptions continueConversation(boolean value) { return flag("continue", value); }
    public ClaudeCodeOptions forkSession(boolean value) { return flag("fork-session", value); }
    public ClaudeCodeOptions persistSession(boolean value) { return flag("no-session-persistence", !value); }
    public ClaudeCodeOptions partialMessages(boolean value) { return flag("include-partial-messages", value); }
    public ClaudeCodeOptions hookEvents(boolean value) { return flag("include-hook-events", value); }
    public ClaudeCodeOptions replayUserMessages(boolean value) { return flag("replay-user-messages", value); }
    public ClaudeCodeOptions fileCheckpointing(boolean value) {
        return environment("CLAUDE_CODE_ENABLE_SDK_FILE_CHECKPOINTING", Boolean.toString(value));
    }
    /** Full native transcript_mirror envelopes go to the event listener in stream order. */
    public ClaudeCodeOptions mirrorTranscript(boolean value) { return flag("session-mirror", value); }
    public ClaudeCodeOptions systemPrompt(String value) {
        if (value == null) initialize.remove("systemPrompt");
        else initialize.putArray("systemPrompt").add(value);
        return this;
    }
    public ClaudeCodeOptions systemPromptBlocks(List<String> value) {
        if (value == null) initialize.remove("systemPrompt");
        else {
            var blocks = initialize.putArray("systemPrompt");
            for (String block : value) blocks.add(block);
        }
        return this;
    }
    public ClaudeCodeOptions appendSystemPrompt(String value) {
        if (value == null) initialize.remove("appendSystemPrompt");
        else initialize.put("appendSystemPrompt", value);
        return this;
    }
    public ClaudeCodeOptions systemPromptSnapshot(Boolean value) {
        if (value == null) initialize.remove("systemPromptSnapshot");
        else initialize.put("systemPromptSnapshot", value);
        return this;
    }
    public ClaudeCodeOptions agents(ObjectNode value) { return initialize("agents", value); }
    public ClaudeCodeOptions jsonSchema(ObjectNode value) { return initialize("jsonSchema", value); }
    public ClaudeCodeOptions forwardSubagentText(boolean value) { initialize.put("forwardSubagentText", value); return this; }
    public ClaudeCodeOptions title(String value) {
        if (value == null) initialize.remove("title"); else initialize.put("title", value);
        return this;
    }
    /**
     * Register any current/future incoming control subtype. Handlers run off the reader
     * and may return a future completed later by a UI or an HTTP permission endpoint.
     */
    public ClaudeCodeOptions handler(String subtype, ClaudeCodeClient.Handler handler) {
        if (handler == null) handlers.remove(subtype); else handlers.put(subtype, handler);
        return this;
    }
    public ClaudeCodeOptions permissionHandler(ClaudeCodeClient.Handler value) { return handler("can_use_tool", value); }
    public ClaudeCodeOptions elicitationHandler(ClaudeCodeClient.Handler value) { return handler("elicitation", value); }
    public ClaudeCodeOptions userDialogHandler(List<String> kinds, ClaudeCodeClient.Handler handler) {
        handler("request_user_dialog", handler);
        if (kinds == null) initialize.remove("supportedDialogKinds");
        else {
            var list = initialize.putArray("supportedDialogKinds");
            for (String kind : kinds) list.add(kind);
        }
        return this;
    }
    /** Alternative to host permission callbacks: an explicitly configured MCP permission tool. */
    public ClaudeCodeOptions permissionPromptTool(String name) { permissionPromptTool = name; return this; }
    /** Register a hook for any native hook event, including future events. */
    public ClaudeCodeOptions hook(String event, String matcher, Duration timeout, ClaudeCodeClient.Handler handler) {
        Objects.requireNonNull(handler);
        String id = "hook-" + hookHandlers.size();
        hookHandlers.put(id, handler);
        ObjectNode hooks = (ObjectNode) initialize.withObject("/hooks");
        var matchers = hooks.withArray(event);
        ObjectNode entry = matchers.addObject();
        if (matcher != null) entry.put("matcher", matcher);
        entry.putArray("hookCallbackIds").add(id);
        if (timeout != null) {
            positive(timeout);
            entry.put("timeout", timeout.toMillis() / 1000.0);
        }
        return this;
    }
    /**
     * In-process MCP bridge. Handler receives the complete mcp_message request and
     * returns a JSON-RPC response (or null for a notification acknowledgment).
     */
    public ClaudeCodeOptions sdkMcpServer(String name, ClaudeCodeClient.Handler handler) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("MCP server name is required");
        mcpHandlers.put(name, Objects.requireNonNull(handler));
        return this;
    }
    public ClaudeCodeOptions agent(String value) { return option("agent", value); }
    public ClaudeCodeOptions fallbackModel(String value) { return option("fallback-model", value); }
    public ClaudeCodeOptions betas(List<String> value) { return option("betas", joined(value)); }
    public ClaudeCodeOptions maxTurns(Integer value) { return option("max-turns", value == null ? null : value.toString()); }
    public ClaudeCodeOptions maxBudgetUsd(java.math.BigDecimal value) { return option("max-budget-usd", value == null ? null : value.toPlainString()); }
    public ClaudeCodeOptions taskBudget(Integer value) { return option("task-budget", value == null ? null : value.toString()); }
    public ClaudeCodeOptions resumeSessionAt(String value) { return option("resume-session-at", value); }
    public ClaudeCodeOptions resumeDropsTurn(String value) { return option("resume-drops-turn", value); }
    public ClaudeCodeOptions permissionPrompts(String value) { return option("permission-prompts", value); }
    public ClaudeCodeOptions allowDangerouslySkipPermissions(boolean value) { return flag("allow-dangerously-skip-permissions", value); }
    public ClaudeCodeOptions pluginDirectories(List<Path> value) {
        return repeat("plugin-dir", value == null ? null : value.stream().map(Path::toString).toList());
    }
    /** Send potentially large plugin declarations on stdin; requires CLI 2.1.261+. */
    public ClaudeCodeOptions plugins(JsonNode value) { return initialize("plugins", value); }
    public ClaudeCodeOptions planModeInstructions(String value) {
        if (value == null) initialize.remove("planModeInstructions"); else initialize.put("planModeInstructions", value);
        return this;
    }
    public ClaudeCodeOptions toolAliases(ObjectNode value) { return initialize("toolAliases", value); }
    /** A native skill visibility filter. Tool permission rules remain independently configurable. */
    public ClaudeCodeOptions skills(List<String> value) {
        if (value == null) initialize.remove("skills");
        else {
            var list = initialize.putArray("skills");
            for (String skill : value) list.add(skill);
        }
        return this;
    }
    public ClaudeCodeOptions promptSuggestions(Boolean value) {
        if (value == null) initialize.remove("promptSuggestions"); else initialize.put("promptSuggestions", value);
        return this;
    }
    public ClaudeCodeOptions agentProgressSummaries(Boolean value) {
        if (value == null) initialize.remove("agentProgressSummaries"); else initialize.put("agentProgressSummaries", value);
        return this;
    }
    public ClaudeCodeOptions perTaskStopAffordance(Boolean value) {
        if (value == null) initialize.remove("perTaskStopAffordance"); else initialize.put("perTaskStopAffordance", value);
        return this;
    }
    public ClaudeCodeOptions thinking(String mode, Integer budgetTokens, String display) {
        if (mode != null && !List.of("adaptive", "enabled", "disabled").contains(mode))
            throw new IllegalArgumentException("Thinking must be adaptive, enabled, disabled, or null");
        if (budgetTokens != null && budgetTokens < 0) throw new IllegalArgumentException("Thinking budget cannot be negative");
        option("thinking", "enabled".equals(mode) ? (budgetTokens == null ? "adaptive" : null) : mode);
        option("max-thinking-tokens", "enabled".equals(mode) && budgetTokens != null ? budgetTokens.toString() : null);
        option("thinking-display", mode == null || "disabled".equals(mode) ? null : display);
        return this;
    }
    /** Sandbox and inline settings merge at launch, independently of setter order. */
    public ClaudeCodeOptions sandbox(ObjectNode value) { sandbox = value == null ? null : value.deepCopy(); return this; }
    public ClaudeCodeOptions managedSettings(ObjectNode value) {
        return option("managed-settings", value == null ? null : value.toString());
    }
    /** Agent SDK AskUserQuestion configuration; null inherits the corresponding native setting. */
    public ClaudeCodeOptions questionOptions(String previewFormat, Boolean extendedQuestions, Boolean optionalDescriptions) {
        if (previewFormat == null) environment.remove("CLAUDE_CODE_QUESTION_PREVIEW_FORMAT");
        else environment.put("CLAUDE_CODE_QUESTION_PREVIEW_FORMAT", previewFormat);
        questionFlag("CLAUDE_CODE_QUESTION_EXTENDED", extendedQuestions);
        questionFlag("CLAUDE_CODE_QUESTION_OPTIONAL_DESCRIPTIONS", optionalDescriptions);
        return this;
    }
    private void questionFlag(String name, Boolean value) {
        if (value == null) environment.remove(name);
        else environment.put(name, value ? "1" : null);
    }
    private ObjectNode settingsWithSandbox() {
        ObjectNode merged = ClaudeCodeClient.object();
        List<String> values = arguments.get("settings");
        if (values != null && !values.isEmpty()) {
            if (values.size() != 1 || values.get(0) == null)
                throw new IllegalArgumentException("Sandbox requires one inline settings object");
            try {
                JsonNode parsed = new com.fasterxml.jackson.databind.ObjectMapper().readTree(values.get(0));
                if (!(parsed instanceof ObjectNode)) throw new IllegalArgumentException("Sandbox requires inline settings");
                merged.setAll((ObjectNode) parsed);
            } catch (java.io.IOException e) {
                throw new IllegalArgumentException("Use inline settings when configuring sandbox", e);
            }
        }
        merged.set("sandbox", sandbox.deepCopy());
        return merged;
    }

    public ClaudeCodeOptions controlTimeout(Duration value) { positive(value); controlTimeout = value; return this; }
    public ClaudeCodeOptions maxLineBytes(int value) {
        if (value < 1024) throw new IllegalArgumentException("maxLineBytes must be at least 1024");
        maxLineBytes = value; return this;
    }
    public ClaudeCodeOptions queueLimits(int events, int writes) {
        if (events < 1 || writes < 1) throw new IllegalArgumentException("Queue sizes must be positive");
        eventQueueSize = events; writeQueueSize = writes; return this;
    }
    static void positive(Duration value) {
        if (value == null || value.isNegative() || value.isZero() || value.toMillis() < 1)
            throw new IllegalArgumentException("A positive timeout is required");
    }

    ClaudeCodeOptions snapshot() {
        if (sandbox != null) settingsWithSandbox();
        if (arguments.containsKey("resume") && arguments.containsKey("continue"))
            throw new IllegalArgumentException("Choose resume or continue");
        if (arguments.containsKey("session-id") && (arguments.containsKey("resume") || arguments.containsKey("continue"))
                && !arguments.containsKey("fork-session"))
            throw new IllegalArgumentException("A resumed session can receive a new ID only with fork-session");
        if (arguments.containsKey("fork-session") && !arguments.containsKey("resume") && !arguments.containsKey("continue"))
            throw new IllegalArgumentException("fork-session requires resume or continue");
        if (arguments.containsKey("session-mirror") && arguments.containsKey("no-session-persistence"))
            throw new IllegalArgumentException("Transcript mirroring requires native session persistence");
        if (permissionPromptTool != null && handlers.containsKey("can_use_tool"))
            throw new IllegalArgumentException("Choose host permission callbacks or an MCP permission tool");
        if (initialize.path("supportedDialogKinds").size() > 0 && !handlers.containsKey("request_user_dialog"))
            throw new IllegalArgumentException("Declared dialog kinds require a handler");
        String file = executable.get(0).toLowerCase(java.util.Locale.ROOT);
        if (file.endsWith(".cmd") || file.endsWith(".bat") || file.endsWith("cmd.exe") || file.equals("cmd"))
            throw new IllegalArgumentException("Use the native Claude executable or an explicit Node + CLI script command");
        return new ClaudeCodeOptions(this);
    }

    /** Inspectable argument tokens; may contain caller-supplied secrets. Do not log them. */
    public List<String> command() {
        ClaudeCodeOptions checked = snapshot();
        List<String> result = new ArrayList<>(checked.executable);
        result.addAll(List.of("--print", "--input-format=stream-json", "--output-format=stream-json", "--verbose"));
        result.add("--permission-prompt-tool=" + (permissionPromptTool == null ? "stdio" : permissionPromptTool));
        for (var entry : arguments.entrySet()) {
            if (sandbox != null && entry.getKey().equals("settings")) continue;
            for (String value : entry.getValue())
                result.add("--" + entry.getKey() + (value == null ? "" : "=" + value));
        }
        if (sandbox != null) result.add("--settings=" + settingsWithSandbox());
        if (!mcpHandlers.isEmpty()) {
            ObjectNode config = ClaudeCodeClient.object();
            ObjectNode servers = config.putObject("mcpServers");
            for (String name : mcpHandlers.keySet()) servers.putObject(name).put("type", "sdk").put("name", name);
            result.add("--mcp-config=" + config);
        }
        if (initialize.has("plugins") && !arguments.containsKey("await-initialize"))
            result.add("--await-initialize");
        return List.copyOf(result);
    }
    ObjectNode initializeRequest() {
        ObjectNode result = initialize.deepCopy();
        result.put("subtype", "initialize");
        if (!mcpHandlers.isEmpty()) {
            var names = result.putArray("sdkMcpServers");
            for (String name : mcpHandlers.keySet()) names.add(name);
        }
        return result;
    }
    Path directory() { return directory; }
    Map<String, String> environment() { return environment; }
    Map<String, ClaudeCodeClient.Handler> handlers() { return handlers; }
    Map<String, ClaudeCodeClient.Handler> hookHandlers() { return hookHandlers; }
    Map<String, ClaudeCodeClient.Handler> mcpHandlers() { return mcpHandlers; }
    Duration controlTimeout() { return controlTimeout; }
    int maxLineBytes() { return maxLineBytes; }
    int eventQueueSize() { return eventQueueSize; }
    int writeQueueSize() { return writeQueueSize; }
}
