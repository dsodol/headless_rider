package com.sodol.ucai.session;

import com.sodol.ucai.anthropic.AnthropicAgent;
import com.sodol.ucai.anthropic.AnthropicConfig;
import com.sodol.ucai.anthropic.AnthropicSettings;
import com.sodol.ucai.anthropic.AnthropicStore;
import com.sodol.ucai.claude.ClaudeAgent;
import com.sodol.ucai.claude.ClaudeConfig;
import com.sodol.ucai.claude.ClaudeStore;
import com.sodol.ucai.codex.CodexAgent;
import com.sodol.ucai.codex.CodexConfig;
import com.sodol.ucai.codex.CodexStore;
import com.sodol.ucai.codex_terminal.CodexTerminalConfig;
import com.sodol.ucai.codex_terminal.CodexTerminalStore;
import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.project.ProjectStore;
import com.sodol.ucai.qwen.QwenAgent;
import com.sodol.ucai.qwen.QwenConfig;
import com.sodol.ucai.qwen.QwenSettings;
import com.sodol.ucai.qwen.QwenStore;
import java.util.List;
import java.util.UUID;

/**
 * The supported programmatic agents and their explicit production wiring.
 * Every agent-specific choice is an exhaustive switch, so adding a constant fails compilation
 * until each place handles it.
 */
public enum AgentType {
    CODEX("openai", "codex-app-server", "Codex", CodexConfig.class),
    CODEX_TERMINAL("openai", "codex-terminal", "Codex Terminal", CodexTerminalConfig.class),
    CLAUDE("anthropic", "claude-code", "Claude Code", ClaudeConfig.class),
    ANTHROPIC("anthropic", "anthropic-api", "Claude API", AnthropicConfig.class),
    QWEN("alibaba", "qwen-api", "Qwen", QwenConfig.class);

    public final String ai, id, label;
    public final Class<? extends SessionConfig> configClass;

    AgentType(String ai, String id, String label, Class<? extends SessionConfig> configClass) {
        this.ai = ai; this.id = id; this.label = label; this.configClass = configClass;
    }

    /** Agents that call a stateless HTTP API: no native process, home or MCP port; UCAI runs their tools in process. */
    public boolean isApi() { return this == QWEN || this == ANTHROPIC; }

    public static AgentType of(Session session) { return of(session.ai(), session.agentType()); }
    public static AgentType of(String ai, String id) {
        for (AgentType type : values()) if (type.ai.equals(ai) && type.id.equals(id)) return type;
        throw new IllegalArgumentException("Unsupported AI or agent type: " + ai + " / " + id);
    }
    /** Either value may be null; the other selects the agent. Neither selects Codex. */
    public static AgentType select(String ai, String id) {
        if (id != null && ai != null) return of(ai, id);
        for (AgentType type : values()) if (type.id.equals(id) || type.ai.equals(ai)) return type;
        if (id == null && ai == null) return CODEX;
        throw new IllegalArgumentException("Unsupported AI or agent type: " + ai + " / " + id);
    }
    public static AgentType of(SessionConfig config) {
        if (config instanceof CodexTerminalConfig) return CODEX_TERMINAL;
        if (config instanceof CodexConfig) return CODEX;
        if (config instanceof ClaudeConfig) return CLAUDE;
        if (config instanceof AnthropicConfig) return ANTHROPIC;
        if (config instanceof QwenConfig) return QWEN;
        throw new IllegalArgumentException("Unsupported session configuration.");
    }
    public SessionConfig defaults(ProjectCatalog catalog, UUID project) {
        return switch (this) {
            case CODEX -> CodexConfig.from(catalog, project);
            case CODEX_TERMINAL -> CodexTerminalConfig.from(catalog, project);
            case CLAUDE -> ClaudeConfig.from(catalog, project);
            case ANTHROPIC -> AnthropicConfig.from(catalog, project);
            case QWEN -> QwenConfig.from(catalog, project);
        };
    }
    public SessionConfig emptyConfig() {
        return switch (this) {
            case CODEX -> new CodexConfig();
            case CODEX_TERMINAL -> new CodexTerminalConfig();
            case CLAUDE -> new ClaudeConfig();
            case ANTHROPIC -> new AnthropicConfig();
            case QWEN -> new QwenConfig();
        };
    }
    public SessionData load(ProjectStore projects, UUID id) throws Exception {
        return switch (this) {
            case CODEX -> new CodexStore(projects).load(id);
            case CODEX_TERMINAL -> new CodexTerminalStore(projects).load(id);
            case CLAUDE -> new ClaudeStore(projects).load(id);
            case ANTHROPIC -> new AnthropicStore(projects).load(id);
            case QWEN -> new QwenStore(projects).load(id);
        };
    }
    /** Saved events of this agent's table, as the store's own event records. */
    public List<?> events(ProjectStore projects, UUID id, long after, int limit) throws Exception {
        return switch (this) {
            case CODEX -> new CodexStore(projects).events(id, after, limit);
            case CODEX_TERMINAL -> new CodexTerminalStore(projects).events(id, after, limit);
            case CLAUDE -> new ClaudeStore(projects).events(id, after, limit);
            case ANTHROPIC -> new AnthropicStore(projects).events(id, after, limit);
            case QWEN -> new QwenStore(projects).events(id, after, limit);
        };
    }
    public UUID create(ProjectStore projects, ProjectCatalog catalog, UUID project, String name,
                       String directory, SessionConfig config) throws Exception {
        if (of(config) != this) throw new IllegalArgumentException("Configuration belongs to a different agent.");
        return switch (this) {
            case CODEX -> new CodexStore(projects).create(catalog, project, name, directory, (CodexConfig) config);
            case CODEX_TERMINAL -> new CodexTerminalStore(projects)
                    .create(catalog, project, name, directory, (CodexTerminalConfig) config);
            case CLAUDE -> new ClaudeStore(projects).create(catalog, project, name, directory, (ClaudeConfig) config);
            case ANTHROPIC -> new AnthropicStore(projects).create(catalog, project, name, directory, (AnthropicConfig) config);
            case QWEN -> new QwenStore(projects).create(catalog, project, name, directory, (QwenConfig) config);
        };
    }
    public void deleteContents(java.sql.Connection connection, String schema, UUID id) throws Exception {
        switch (this) {
            case CODEX -> CodexStore.deleteContents(connection, schema, id);
            case CODEX_TERMINAL -> CodexTerminalStore.deleteContents(connection, schema, id);
            case CLAUDE -> ClaudeStore.deleteContents(connection, schema, id);
            case ANTHROPIC -> AnthropicStore.deleteContents(connection, schema, id);
            case QWEN -> QwenStore.deleteContents(connection, schema, id);
        }
    }
    /** HTTP command receipts and the agent session table they reference. */
    public String commandTable() {
        return switch (this) {
            case CODEX -> "codex_http_command";
            case CODEX_TERMINAL -> "codex_terminal_http_command";
            case CLAUDE -> "claude_http_command";
            case ANTHROPIC -> "anthropic_http_command";
            case QWEN -> "qwen_http_command";
        };
    }
    public String sessionTable() {
        return switch (this) {
            case CODEX -> "codex_session";
            case CODEX_TERMINAL -> "codex_terminal_session";
            case CLAUDE -> "claude_session";
            case ANTHROPIC -> "anthropic_session";
            case QWEN -> "qwen_session";
        };
    }
    /** The event table of an API agent, whose events are its whole conversation; null for CLI agents. */
    public String apiEventTable() {
        return switch (this) {
            case CODEX, CODEX_TERMINAL, CLAUDE -> null;
            case ANTHROPIC -> "anthropic_event";
            case QWEN -> "qwen_event";
        };
    }
    public SessionAgent agent(ProjectStore projects, UUID id, SessionAgent.Listener listener, List<String> command) {
        return agent(projects, id, listener, command, new AgentHomes());
    }
    public SessionAgent agent(ProjectStore projects, UUID id, SessionAgent.Listener listener, List<String> command, AgentHomes homes) {
        return agent(projects, id, listener, command, homes, new QwenSettings(), new AnthropicSettings(), () -> true);
    }
    /** claudeChannelServer: whether Claude sessions may launch the hr-channel server; read on each connection. */
    public SessionAgent agent(ProjectStore projects, UUID id, SessionAgent.Listener listener, List<String> command,
                              AgentHomes homes, QwenSettings qwen, AnthropicSettings anthropic,
                              java.util.function.BooleanSupplier claudeChannelServer) {
        return switch (this) {
            case CODEX -> new CodexAgent(new CodexStore(projects), id, listener, command, homes);
            case CODEX_TERMINAL -> new com.sodol.ucai.codex_terminal.CodexTerminalAgent(
                    new CodexTerminalStore(projects), id, listener);
            case CLAUDE -> new ClaudeAgent(new ClaudeStore(projects), id, listener, command, homes, claudeChannelServer);
            case ANTHROPIC -> new AnthropicAgent(new AnthropicStore(projects), id, listener, anthropic);
            case QWEN -> new QwenAgent(new QwenStore(projects), id, listener, qwen);
        };
    }
}
