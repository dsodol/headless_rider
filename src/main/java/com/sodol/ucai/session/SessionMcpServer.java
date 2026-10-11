package com.sodol.ucai.session;

import com.sodol.dscw.mcp.generic.McpContext;
import com.sodol.dscw.mcp.generic.McpServerStandalone;
import com.sodol.dscw.mcp.generic.McpSettingsCfg;
import com.sodol.infra.SandboxRegistryRealPaths;
import com.sodol.japp.subapps.headless_rider.HeadlessRiderTools;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/** Session-private loopback endpoint using the same MCP protocol and tools as HR. */
public final class SessionMcpServer extends McpServerStandalone<McpSettingsCfg> {
    private final McpContext context;
    private final String cwd;
    private final int port;
    private final boolean channelEnabled;
    private final String channelId = UUID.randomUUID().toString();
    private final com.sodol.japp.subapps.headless_rider.ChannelHub channel = new com.sodol.japp.subapps.headless_rider.ChannelHub();
    private ExecutorService executor;

    public SessionMcpServer(String cwd, SessionConfig config) { this(cwd, config, null); }

    public SessionMcpServer(String cwd, SessionConfig config, SessionAgent.Listener listener) { this(cwd, config, listener, false); }

    /** channel: serve the hr-channel endpoint; the Claude agent decides with ClaudeConfig.usesChannel. */
    public SessionMcpServer(String cwd, SessionConfig config, SessionAgent.Listener listener, boolean channel) {
        super(settings(), "UCAI", "1.0", "Project tools for this UCAI session.");
        this.cwd = cwd;
        port = config.mcpPort;
        channelEnabled = channel;
        context = getOrCreateContext(UUID.randomUUID().toString());
        registerTools(context, cwd, config, listener);
    }

    /** The session's HR tool set and directory sandbox; also used in process by API-based agents. */
    public static void registerTools(McpContext context, String cwd, SessionConfig config, SessionAgent.Listener listener) {
        List<String> roots = new ArrayList<>();
        roots.add(cwd);
        for (String directory : config.mcpDirectories) if (!roots.contains(directory)) roots.add(directory);
        SandboxRegistryRealPaths registry = new SandboxRegistryRealPaths(cwd, roots.toArray(String[]::new));
        if (config.developmentTools) HeadlessRiderTools.registerTools(context, registry);
        else HeadlessRiderTools.registerReadOnlyTools(context, registry);
        if (config.mcpDesktopTools && listener != null) listener.registerMcpTools(context, registry, config.developmentTools);
    }

    private static McpSettingsCfg settings() {
        McpSettingsCfg settings = new McpSettingsCfg();
        settings.setAuthEnabled(false);
        settings.setMcpPort(0);
        return settings;
    }

    @Override public synchronized void start() throws IOException {
        if (httpServer != null) return;
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        httpServer.createContext(context.getPath(), new HttpHandler() {
            @Override public void handle(HttpExchange exchange) throws IOException {
                endpointHandler.handleMcpRequest(context, exchange);
            }
        });
        if (channelEnabled) httpServer.createContext("/" + channelId + "/channel", channel.handlerFor(channelId));
        executor = Executors.newFixedThreadPool(4, new ThreadFactory() {
            @Override public Thread newThread(Runnable action) {
                Thread thread = new Thread(action, "ucai-agent-mcp");
                thread.setDaemon(true);
                return thread;
            }
        });
        httpServer.setExecutor(executor);
        httpServer.start();
    }

    public com.fasterxml.jackson.databind.node.ObjectNode channelServerConfig() {
        if (!channelEnabled || httpServer == null) throw new IllegalStateException("Claude channel is disabled or disconnected.");
        // The app URL matches the loopback address this server binds in start().
        return com.sodol.headless_rider.channel.ChannelMcpServerMain.launchConfig(
                "http://127.0.0.1:" + httpServer.getAddress().getPort(), channelId, cwd);
    }

    public boolean hasChannel() { return channelEnabled; }

    public synchronized void pushChannel(String text) {
        if (!channelEnabled || httpServer == null) throw new IllegalStateException("Claude channel is disabled or disconnected.");
        channel.push(channelId, text, java.util.Map.of("source", "ucai"));
    }

    public String url() { return "http://127.0.0.1:" + httpServer.getAddress().getPort() + context.getPath(); }
    @Override public boolean isRunning() { return httpServer != null; }
    @Override public synchronized void stop() {
        channel.removeSession(channelId);
        if (httpServer != null) { httpServer.stop(0); httpServer = null; }
        if (executor != null) { executor.shutdownNow(); executor = null; }
    }
}
