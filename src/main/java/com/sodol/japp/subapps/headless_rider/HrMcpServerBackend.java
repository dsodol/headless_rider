package com.sodol.japp.subapps.headless_rider;

import com.sodol.dscw.mcp.generic.McpBackendSettingsCfg;
import com.sodol.dscw.mcp.generic.McpServerBackend;
import com.sun.net.httpserver.HttpHandler;

/**
 * HeadlessRider's MCP HTTP backend.
 *
 * <p>Identical to {@link McpServerBackend} except it opens up the framework's
 * {@code registerEndpoint}/{@code removeEndpoint} seam (which is {@code protected})
 * so the subapp can mount per-session channel poll endpoints on the same HTTP server
 * that already serves the {@code hr-mcp} tool contexts. The channel server polls
 * {@code GET /<uuid>/channel} to drain queued messages destined for Claude Code.
 */
public class HrMcpServerBackend extends McpServerBackend {

    public HrMcpServerBackend(McpBackendSettingsCfg settings, String serverName,
                              String serverVersion, String instructions) {
        super(settings, serverName, serverVersion, instructions);
    }

    /** Mount the channel poll endpoint for a session at {@code /<uuid>/channel}. */
    public void registerChannelEndpoint(String sessionId, HttpHandler handler) {
        registerEndpoint("/" + sessionId + "/channel", handler);
    }

    /** Remove a session's channel poll endpoint (no-op if absent). */
    public void removeChannelEndpoint(String sessionId) {
        removeEndpoint("/" + sessionId + "/channel");
    }
}
