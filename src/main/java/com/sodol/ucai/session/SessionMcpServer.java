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
    private final int port;
    private final boolean channelEnabled;
    private final String channelId = UUID.randomUUID().toString();
    private final com.sodol.japp.subapps.headless_rider.ChannelHub channel = new com.sodol.japp.subapps.headless_rider.ChannelHub();
    private ExecutorService executor;

    public SessionMcpServer(String cwd, SessionConfig config) { this(cwd, config, null); }

    public SessionMcpServer(String cwd, SessionConfig config, SessionAgent.Listener listener) {
        super(settings(), "UCAI", "1.0", "Project tools for this UCAI session.");
        port = config.mcpPort;
        channelEnabled = config.mcpEnabled && config instanceof com.sodol.ucai.claude.ClaudeConfig claude && claude.channelEnabled;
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
        var entry = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        entry.put("command", java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java.exe").toString());
        var args = entry.putArray("args");
        args.add("--enable-native-access=ALL-UNNAMED").add("-cp");
        List<String> classpath = new ArrayList<>();
        for (String path : System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)))
            classpath.add(java.nio.file.Path.of(path).toAbsolutePath().normalize().toString());
        args.add(String.join(java.io.File.pathSeparator, classpath));
        args.add("com.sodol.headless_rider.channel.ChannelMcpServerMain");
        args.add("--session-id").add(channelId);
        args.add("--app-url").add("http://127.0.0.1:" + httpServer.getAddress().getPort());
        return entry;
    }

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
