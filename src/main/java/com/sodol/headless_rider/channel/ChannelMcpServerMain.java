package com.sodol.headless_rider.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.dscw.mcp.generic.McpBackendSettingsCfg;
import com.sodol.dscw.mcp.generic.McpServerStdio;
import com.sodol.infra.AppLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.invoke.MethodHandles;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Standalone stdio MCP server that acts as a Claude Code <b>channel</b> for one
 * HeadlessRider session. Claude Code spawns it as a subprocess (via the session's
 * {@code --mcp-config} {@code hr-channel} entry) and registers a channel notification
 * listener because we declare the {@code claude/channel} capability.
 *
 * <p>It is one-way (app to Claude Code): a daemon poller short-polls the app's HTTP
 * server at {@code GET <app-url>/<session-id>/channel}, draining queued messages and
 * forwarding each as a {@code notifications/claude/channel}. Claude Code surfaces them
 * in-session as {@code <channel source="hr-channel" ...>content</channel>}.
 *
 * <p>Reuses japp's {@link McpServerStdio} for JSON-RPC plumbing (initialize/version
 * negotiation, ping, tools/list). We run our own loop rather than {@code runStdio()}
 * so a second thread can push notifications and so we can inject the channel capability
 * into the initialize response (which the framework otherwise hardcodes to tools+logging).
 *
 * <p><b>stdout is the JSON-RPC transport</b> — nothing else may write to it. Logging is
 * file-only via {@link AppLogger}; diagnostics go to stderr.
 *
 * <p>Args: {@code --session-id <uuid> --app-url http://localhost:<port> --wd <dir>}.
 */
public final class ChannelMcpServerMain {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String SERVER_NAME = "hr-channel";
    private static final String INSTRUCTIONS =
            "Messages arrive as <channel source=\"hr-channel\" ...>. They are one-way pushes "
            + "from the HeadlessRider app: read them and act on them; no reply is expected.";

    /** Serializes all stdout writes (the request-loop responses and the poller notifications). */
    private static final Object WRITE_LOCK = new Object();
    private static final PrintStream OUT = System.out;

    private ChannelMcpServerMain() {}

    /**
     * The stdio mcp-config entry that launches this server for one app session: a fresh JVM
     * with the calling app's java executable and classpath, so it loads the same compiled
     * classes. The classpath goes through unchanged; the child's launcher expands its
     * wildcards, including ones that match nothing.
     */
    public static ObjectNode launchConfig(String appUrl, String sessionId, String wd) {
        ObjectNode entry = JSON.createObjectNode();
        entry.put("command", Path.of(System.getProperty("java.home"), "bin", "java").toString());
        var args = entry.putArray("args");
        args.add("--enable-native-access=ALL-UNNAMED");
        args.add("-cp");
        args.add(System.getProperty("java.class.path"));
        args.add(ChannelMcpServerMain.class.getName());
        args.add("--session-id");
        args.add(sessionId);
        args.add("--app-url");
        args.add(appUrl);
        args.add("--wd");
        args.add(wd);
        return entry;
    }

    public static void main(String[] args) throws Exception {
        String sessionId = argValue(args, "--session-id");
        String appUrl = stripTrailingSlash(argValue(args, "--app-url"));
        String wd = argValue(args, "--wd");

        if (sessionId == null || appUrl == null) {
            System.err.println("[hr-channel] missing --session-id or --app-url");
            return;
        }
        if (wd != null) {
            AppLogger.initialize(Path.of(wd), ChannelMcpServerMain.class);  // file only, no console
        }
        log.info("hr-channel starting: session={} appUrl={}", sessionId, appUrl);

        McpBackendSettingsCfg settings = new McpBackendSettingsCfg();
        settings.setStandaloneMode(true);
        settings.setAuthEnabled(false);
        // Build the stdio server but do NOT start() it: we only use its message handling,
        // not its HTTP transport, so no port is bound.
        McpServerStdio server = new McpServerStdio(settings, SERVER_NAME, "1.0.0", INSTRUCTIONS);

        AtomicBoolean initialized = new AtomicBoolean(false);
        Thread poller = new Thread(() -> pollLoop(appUrl, sessionId, initialized), "hr-channel-poller");
        poller.setDaemon(true);
        poller.start();

        runStdioLoop(server, initialized);
        log.info("hr-channel stdin EOF — exiting");
    }

    /** Read JSON-RPC requests from stdin, answer via the framework handler, push responses. */
    private static void runStdioLoop(McpServerStdio server, AtomicBoolean initialized) {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        try {
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                try {
                    JsonNode request = JSON.readTree(line);
                    String method = request.path("method").asText("");
                    if ("notifications/initialized".equals(method) || "initialized".equals(method)) {
                        initialized.set(true);
                        log.debug("client initialized — poller may emit");
                        continue;
                    }
                    JsonNode response = server.handleMessage(request);
                    if (response != null) {
                        if ("initialize".equals(method)) {
                            injectChannelCapability(response);
                        }
                        writeLine(JSON.writeValueAsString(response));
                    }
                } catch (Exception e) {
                    log.error("error handling stdin line: {}", e.getMessage(), e);
                }
            }
        } catch (Exception e) {
            log.error("stdin read error: {}", e.getMessage(), e);
        }
    }

    /** Merge {@code capabilities.experimental["claude/channel"] = {}} into an initialize result. */
    private static void injectChannelCapability(JsonNode response) {
        JsonNode result = response.get("result");
        if (!(result instanceof ObjectNode resultObj)) return;
        ObjectNode caps = result.get("capabilities") instanceof ObjectNode existing
                ? existing
                : resultObj.putObject("capabilities");
        ObjectNode experimental = caps.get("experimental") instanceof ObjectNode existingExp
                ? existingExp
                : caps.putObject("experimental");
        experimental.set("claude/channel", JSON.createObjectNode());
    }

    /** Short-poll the app for queued messages and forward each as a channel notification. */
    private static void pollLoop(String appUrl, String sessionId, AtomicBoolean initialized) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        String url = appUrl + "/" + sessionId + "/channel";
        while (true) {
            try {
                if (!initialized.get()) {
                    Thread.sleep(200);
                    continue;
                }
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(10))
                        .GET()
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    JsonNode messages = JSON.readTree(resp.body()).path("messages");
                    for (JsonNode m : messages) {
                        emitNotification(m.path("content").asText(""), m.path("meta"));
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.trace("poll attempt failed: {}", e.getMessage());
            }
            try {
                Thread.sleep(750);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Write a {@code notifications/claude/channel} for one message to stdout. */
    private static void emitNotification(String content, JsonNode meta) {
        ObjectNode notif = JSON.createObjectNode();
        notif.put("jsonrpc", "2.0");
        notif.put("method", "notifications/claude/channel");
        ObjectNode params = notif.putObject("params");
        params.put("content", content);
        ObjectNode metaNode = params.putObject("meta");
        if (meta != null && meta.isObject()) {
            meta.fields().forEachRemaining(e -> metaNode.put(e.getKey(), e.getValue().asText("")));
        }
        try {
            writeLine(JSON.writeValueAsString(notif));
            log.debug("emitted channel notification ({} chars)", content.length());
        } catch (Exception e) {
            log.error("failed to emit notification: {}", e.getMessage(), e);
        }
    }

    private static void writeLine(String json) {
        synchronized (WRITE_LOCK) {
            OUT.println(json);
            OUT.flush();
        }
    }

    private static String argValue(String[] args, String name) {
        for (int i = 0; i < args.length - 1; i++) {
            if (name.equals(args[i])) return args[i + 1];
        }
        return null;
    }

    private static String stripTrailingSlash(String s) {
        if (s == null) return null;
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
