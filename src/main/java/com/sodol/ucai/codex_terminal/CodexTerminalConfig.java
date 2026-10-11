package com.sodol.ucai.codex_terminal;

import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.session.SessionConfig;
import java.util.List;
import java.util.UUID;

/**
 * Launch settings for an interactive Codex CLI running in a terminal. These are the knobs the
 * command line carries; unlike the app-server agent there is no protocol to change them later, so
 * every value is fixed when the process starts and a change applies to the next launch.
 *
 * <p>Deliberately not a subclass of the app-server {@code CodexConfig}: agent selection dispatches
 * on the configuration type, so a shared supertype would make a terminal session look like an
 * app-server one.</p>
 */
public final class CodexTerminalConfig extends SessionConfig {
    /** Same defaults as HR's Codex UI: file changes go through MCP unless native writes are enabled. */
    public String sandbox = "read-only";
    public String approvalPolicy = "on-request";

    public static CodexTerminalConfig from(ProjectCatalog catalog, UUID project) {
        CodexTerminalConfig config = new CodexTerminalConfig();
        config.applyDefaults(catalog, project);
        return config;
    }

    @Override public void validate() {
        super.validate();
        if (sandbox == null || approvalPolicy == null)
            throw new IllegalArgumentException("Codex terminal settings use empty values, not null.");
        if (!List.of("read-only", "workspace-write", "danger-full-access").contains(sandbox))
            throw new IllegalArgumentException("Unsupported Codex sandbox.");
        if (!List.of("on-request", "untrusted", "never").contains(approvalPolicy))
            throw new IllegalArgumentException("Unsupported Codex approval policy.");
        // Efforts are per model and new levels ship over time; the model rejects a pair it refuses.
        if (effort.isBlank() != effort.isEmpty())
            throw new IllegalArgumentException("Reasoning effort is a level name or empty for the model default.");
        if (mcpPort < 0) throw new IllegalArgumentException("MCP port must be 0 (automatic) or a port number.");
    }

    /**
     * The interactive {@code codex} command line, shaped like HR's Codex UI so both launch the CLI
     * the same way. The per-session MCP server is injected with {@code -c} overrides so the user's
     * config.toml is untouched. A resumed session omits the initial prompt: it has already been sent.
     */
    public String command(String nativeSessionId, String mcpUrl) {
        validate();
        StringBuilder command = new StringBuilder("codex");
        if (nativeSessionId != null && !nativeSessionId.isBlank())
            command.append(" resume ").append(nativeSessionId);
        if (!model.isBlank() && !"default".equalsIgnoreCase(model)) command.append(" -m ").append(quote(model));
        command.append(" -s ").append(sandbox).append(" -a ").append(approvalPolicy);
        if (!effort.isEmpty()) command.append(" -c ").append(quote("model_reasoning_effort=\"" + effort + "\""));
        // Both shell tools must go, or the model still reaches a shell through the other one.
        if (disableShellTools) command.append(" -c features.shell_tool=false -c features.unified_exec=false");
        if (mcpEnabled && mcpUrl != null) {
            command.append(" -c ").append(quote("mcp_servers.ucai.url=\"" + mcpUrl + "\""));
            if (autoApproveMcpTools)
                command.append(" -c ").append(quote("mcp_servers.ucai.default_tools_approval_mode=\"approve\""));
        }
        // Positional prompt, only on a first launch, so resuming never re-sends it.
        if ((nativeSessionId == null || nativeSessionId.isBlank()) && !initialPrompt.isBlank())
            command.append(' ').append(quote(initialPrompt.trim()));
        return command.toString();
    }

    /** Quote one argument for CreateProcessW, as HR's Codex UI does. */
    private static String quote(String value) { return "\"" + value.replace("\"", "\\\"") + "\""; }
}
