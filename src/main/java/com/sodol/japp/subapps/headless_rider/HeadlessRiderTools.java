package com.sodol.japp.subapps.headless_rider;

import com.sodol.dscw.mcp.generic.McpContext;
import com.sodol.dscw.mcp.tools.EchoTool;
import org.eclipse.swt.widgets.Display;
import com.sodol.dscw.mcp.tools.debug_tools.*;
import com.sodol.dscw.mcp.tools.env_tools.*;
import com.sodol.dscw.mcp.tools.file_tools.*;
import com.sodol.dscw.mcp.tools.git_tools.GitTool;
import com.sodol.infra.SandboxRegistryRealPaths;

/**
 * Registers DevMcp tools on a given MCP context with a session-specific sandbox registry.
 * Mirrors the tool set from DevMcp.registerTools().
 */
public class HeadlessRiderTools {

    /**
     * Register all DevMcp tools on the given context.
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
        FileSnapshotStore snapshots = new FileSnapshotStore();
        ctx.addTool(() -> new EchoTool(), EchoTool.schema());
        ctx.addTool(() -> new ListDirTool(registry, false, null), ListDirTool.schema(registry));
        ctx.addTool(() -> new ReadFileTool(registry, snapshots, null), ReadFileTool.schema());
        ctx.addTool(() -> new GlobTool(registry, null), GlobTool.schema());
        ctx.addTool(() -> new GrepTool(registry, null), GrepTool.schema());
        ctx.addTool(() -> new FileExistsTool(registry, null), FileExistsTool.schema());
        ctx.addTool(() -> new FileInfoTool(registry, null), FileInfoTool.schema());
        ctx.addTool(() -> new TailFileTool(registry, null), TailFileTool.schema());
        ctx.addTool(() -> new DiffTool(registry, null), DiffTool.schema());
        ctx.addTool(() -> new DeltaTool(registry, snapshots, null), DeltaTool.schema());
    }

    public static void registerTools(McpContext ctx, SandboxRegistryRealPaths registry, Display display) {

        ctx.addTool(() -> new EchoTool(), EchoTool.schema());

        // Permission prompt tool for Claude Code interactive prompts
        if (display != null) {
            ctx.addTool(() -> new PermissionPromptTool(display), PermissionPromptTool.schema());
        }

        // File tools
        // Per-session delta baseline ledger (DevMcp has one per server; here roots differ per session)
        FileSnapshotStore snapshots = new FileSnapshotStore();
        ctx.addTool(() -> new ListDirTool(registry, false, null), ListDirTool.schema(registry));
        ctx.addTool(() -> new ReadFileTool(registry, snapshots, null), ReadFileTool.schema());
        ctx.addTool(() -> new WriteFileTool(registry, snapshots, null), WriteFileTool.schema());
        ctx.addTool(() -> new EditFileTool(registry, snapshots, null), EditFileTool.schema());
        ctx.addTool(() -> new CopyFileTool(registry, null), CopyFileTool.schema());
        ctx.addTool(() -> new MoveFileTool(registry, null), MoveFileTool.schema());
        ctx.addTool(() -> new RenameFileTool(registry, null), RenameFileTool.schema());
        ctx.addTool(() -> new DeleteFileTool(registry, null), DeleteFileTool.schema());
        ctx.addTool(() -> new CreateDirTool(registry, null), CreateDirTool.schema());
        ctx.addTool(() -> new GlobTool(registry, null), GlobTool.schema());
        ctx.addTool(() -> new GrepTool(registry, null), GrepTool.schema());
        ctx.addTool(() -> new FileExistsTool(registry, null), FileExistsTool.schema());
        ctx.addTool(() -> new FileInfoTool(registry, null), FileInfoTool.schema());
        ctx.addTool(() -> new TailFileTool(registry, null), TailFileTool.schema());
        ctx.addTool(() -> new DiffTool(registry, null), DiffTool.schema());
        ctx.addTool(() -> new DeltaTool(registry, snapshots, null), DeltaTool.schema());
        ctx.addTool(() -> new WebgetTool(registry, null), WebgetTool.schema());

        // Git tools
        ctx.addTool(() -> new GitTool(registry, null), GitTool.schema());

        // Env tools
        ctx.addTool(() -> new CompileTool(registry, null), CompileTool.schema());
        ctx.addTool(() -> new CleanTool(registry, null), CleanTool.schema());
        ctx.addTool(() -> new RunTool(registry, null), RunTool.schema());
        ctx.addTool(() -> new ListAppsTool(registry, null), ListAppsTool.schema());
        ctx.addTool(() -> new GenerateIconTool(registry, null), GenerateIconTool.schema());
        ctx.addTool(() -> new PngToIcoTool(registry, null), PngToIcoTool.schema());
        ctx.addTool(() -> new RunJavaSourceTool(registry, null), RunJavaSourceTool.schema());
        ctx.addTool(() -> new IsProcessRunningTool(null), IsProcessRunningTool.schema());
        ctx.addTool(() -> new KillProcessTool(null), KillProcessTool.schema());
        ctx.addTool(() -> new HttpRequestTool(null), HttpRequestTool.schema());

        // Debug tools
        ctx.addTool(() -> new DebugConnectTool(null), DebugConnectTool.schema());
        ctx.addTool(() -> new DebugDisconnectTool(null), DebugDisconnectTool.schema());
        ctx.addTool(() -> new DebugStatusTool(null), DebugStatusTool.schema());
        ctx.addTool(() -> new DebugThreadsTool(null), DebugThreadsTool.schema());
        ctx.addTool(() -> new DebugSuspendTool(null), DebugSuspendTool.schema());
        ctx.addTool(() -> new DebugResumeTool(null), DebugResumeTool.schema());
        ctx.addTool(() -> new DebugContinueTool(null), DebugContinueTool.schema());
        ctx.addTool(() -> new DebugStepOverTool(null), DebugStepOverTool.schema());
        ctx.addTool(() -> new DebugStepIntoTool(null), DebugStepIntoTool.schema());
        ctx.addTool(() -> new DebugStepOutTool(null), DebugStepOutTool.schema());
        ctx.addTool(() -> new DebugBreakTool(null), DebugBreakTool.schema());
        ctx.addTool(() -> new DebugBreaksTool(null), DebugBreaksTool.schema());
        ctx.addTool(() -> new DebugDeleteTool(null), DebugDeleteTool.schema());
        ctx.addTool(() -> new DebugStackTool(null), DebugStackTool.schema());
        ctx.addTool(() -> new DebugFrameTool(null), DebugFrameTool.schema());
        ctx.addTool(() -> new DebugLocalsTool(null), DebugLocalsTool.schema());
        ctx.addTool(() -> new DebugEvalTool(null), DebugEvalTool.schema());
    }
}
