package com.sodol.japp.subapps.headless_rider;

import com.sodol.dscw.mcp.generic.McpContext;
import com.sodol.dscw.mcp.tools.AgentToolSet;
import com.sodol.infra.SandboxRegistryRealPaths;
import org.eclipse.swt.widgets.Display;

/**
 * Registers the agent tool set ({@link AgentToolSet}) on a given MCP context with a
 * session-specific sandbox registry, plus HR's own permission_prompt.
 */
public class HeadlessRiderTools {

    /**
     * Register all agent tools on the given context.
     *
     * @param ctx      MCP context to register tools on
     * @param registry Sandbox registry scoped to this session's directories
     */
    public static void registerTools(McpContext ctx, SandboxRegistryRealPaths registry) {
        registerTools(ctx, registry, null);
    }

    /**
     * Register only READ tools on the given context — for the Codex "participant" observer, which
     * must be able to read the repo to follow a Claude session but must never mutate it. Because
     * MCP tools execute inside HeadlessRider (not inside Codex's sandbox), safety here means the
     * write/edit/delete/exec tools are simply <em>not registered</em>, not merely sandboxed.
     * No {@code provide_opinion} tool is added here; the participant adds that itself.
     */
    public static void registerReadOnlyTools(McpContext ctx, SandboxRegistryRealPaths registry) {
        AgentToolSet.registerReadOnlyTools(ctx, registry, null);
    }

    public static void registerTools(McpContext ctx, SandboxRegistryRealPaths registry, Display display) {
        AgentToolSet.registerTools(ctx, registry, null);

        // Permission prompt tool for Claude Code interactive prompts
        if (display != null) {
            ctx.addTool(() -> new PermissionPromptTool(display), PermissionPromptTool.schema());
        }
    }
}
