package com.sodol.japp.subapps.codex_ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.dscw.mcp.generic.McpBackendSettingsCfg;
import com.sodol.dscw.mcp.generic.McpContext;
import com.sodol.dscw.mcp.generic.McpServerBackend;
import com.sodol.infra.SandboxRegistryRealPaths;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Entry;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Kind;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Tail;
import com.sodol.japp.subapps.headless_rider.HeadlessRiderTools;
import com.sodol.japp.subapps.headless_rider.TranscriptView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Orchestrates one Codex "participant" observer attached to a Claude Code session. It:
 * <ol>
 *   <li>hosts a private, read-only MCP context (read tools + {@code provide_opinion}),</li>
 *   <li>launches a {@code codex app-server} child and opens a read-only thread whose standing
 *       instructions make it a silent observer,</li>
 *   <li>tails the Claude session's transcript and feeds new events to the thread via
 *       {@code thread/inject_items} (no turn, no chatter),</li>
 *   <li>on demand, runs a {@code turn/start} asking for an opinion, which Codex returns through
 *       {@code provide_opinion}.</li>
 * </ol>
 *
 * <h2>Isolation contract</h2>
 * Nothing here may crash the host or touch the Claude session. It only <em>reads</em> the Claude
 * transcript file and runs a separate process; it never writes to Claude's terminal or MCP
 * context. Every step is wrapped; failures set {@link State#ERROR} and report via the status sink.
 * The attach sequence and all I/O run off the UI thread.
 */
public class CodexParticipant {

    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private static final long FEED_POLL_MS = 1500;
    private static final long INIT_TIMEOUT_MS = 15_000;
    private static final long THREAD_START_TIMEOUT_MS = 20_000;

    private static final String OBSERVER_PROMPT = """
            You are a silent observer participating in a Claude Code coding session. You will \
            receive, as user messages, a running feed of that session's conversation and actions \
            (messages, and notes such as "Claude used tool Read <file>"). Follow along. When the \
            feed shows a file was read or changed, read it yourself with your read-only tools so \
            your understanding of the code stays current with Claude's. \
            Do NOT reply, comment, or take any action in response to the feed — just absorb it and \
            stay silent. You have only read-only tools; never attempt to modify anything. \
            When, and only when, you receive a message explicitly asking for your opinion, respond \
            by calling the provide_opinion tool exactly once with your full view. Never call \
            provide_opinion otherwise.""";

    /** Observable lifecycle; the panel turns these into status text. */
    public enum State { IDLE, STARTING, OBSERVING, THINKING, ERROR, DETACHED }

    private final String ccLabel;
    private final Path ccWorkingDir;
    private final java.util.function.Supplier<java.util.Map<String, String>> environment;
    private final TranscriptView.Source ccSource;
    private final ParticipantTranscript transcript;
    private final Consumer<String> statusSink;   // called off the UI thread; panel marshals

    private final String obsId = "obs-" + UUID.randomUUID().toString().substring(0, 8);
    private final AtomicReference<State> state = new AtomicReference<>(State.IDLE);

    private volatile McpServerBackend obsServer;
    private volatile CodexAppServerClient client;
    private volatile String threadId;
    private volatile String activeTurnId;
    private volatile ScheduledExecutorService feedPoller;
    private volatile long ccOffset = 0;
    private volatile boolean detached = false;

    public CodexParticipant(String ccLabel, Path ccWorkingDir, TranscriptView.Source ccSource,
                            Path transcriptFile, Consumer<String> statusSink) {
        this(ccLabel, ccWorkingDir, ccSource, transcriptFile, statusSink, null);
    }

    public CodexParticipant(String ccLabel, Path ccWorkingDir, TranscriptView.Source ccSource,
                            Path transcriptFile, Consumer<String> statusSink,
                            java.util.function.Supplier<java.util.Map<String, String>> environment) {
        this.environment = environment;
        this.ccLabel = ccLabel;
        this.ccWorkingDir = ccWorkingDir;
        this.ccSource = ccSource;
        this.transcript = new ParticipantTranscript(transcriptFile);
        this.statusSink = statusSink;
    }

    /** The observer's own transcript, for a {@link TranscriptView} in the panel. */
    public TranscriptView.Source transcriptSource() {
        return transcript;
    }

    public State state() {
        return state.get();
    }

    public boolean isAttached() {
        State s = state.get();
        return s == State.STARTING || s == State.OBSERVING || s == State.THINKING;
    }

    // ==================================================================== attach / detach

    /** Begin observing. Returns immediately; the work runs on a worker thread. Never throws. */
    public synchronized void attach() {
        if (isAttached()) return;
        detached = false;
        setState(State.STARTING, "Starting Codex observer…");
        transcript.reset();
        transcript.appendNote("Attaching Codex participant to " + ccLabel + "…");

        Thread worker = new Thread(this::attachWorker, "codex-participant-attach-" + obsId);
        worker.setDaemon(true);
        worker.start();
    }

    private void attachWorker() {
        try {
            // 1) private read-only MCP host on a free port
            int port = freePort();
            obsServer = startMcpServer(port);
            McpContext ctx = obsServer.getOrCreateContext(obsId);
            SandboxRegistryRealPaths registry = new SandboxRegistryRealPaths(
                    ccWorkingDir.toString(), new String[]{ccWorkingDir.toString()});
            HeadlessRiderTools.registerReadOnlyTools(ctx, registry);
            ctx.addTool(() -> new ProvideOpinionTool(this::onOpinion), ProvideOpinionTool.schema());
            String mcpUrl = "http://localhost:" + port + "/" + obsId + "/mcp";

            // 2) launch the app-server child
            client = new CodexAppServerClient("codex-" + obsId, this::onNotification, this::onFatal);
            boolean started = client.start(buildCommand(mcpUrl), ccWorkingDir, environment == null ? null : environment.get());
            if (!started) {
                fail("Could not launch `codex app-server`. Is the Codex CLI on PATH?");
                return;
            }

            // 3) initialize handshake
            client.request("initialize", initializeParams(), INIT_TIMEOUT_MS).join();
            client.notify("initialized", CodexAppServerClient.obj());

            // 4) open the observer thread
            JsonNode threadResult = client.request("thread/start", threadStartParams(),
                    THREAD_START_TIMEOUT_MS).join();
            threadId = extractThreadId(threadResult);
            if (threadId == null || threadId.isBlank()) {
                fail("app-server did not return a thread id.");
                return;
            }

            // 5) backfill the conversation so far, then poll for new events
            setState(State.OBSERVING, "Backfilling conversation…");
            feedOnce(true);
            startFeedPoller();
            setState(State.OBSERVING, "Observing · caught up");
            transcript.appendNote("Observer ready. It will watch silently until asked for an opinion.");
        } catch (Exception e) {
            log.warn("[{}] attach failed: {}", obsId, e.toString());
            fail("Attach failed: " + rootMessage(e));
        }
    }

    /** Stop observing and release everything. Safe to call repeatedly; never throws. */
    public synchronized void detach() {
        detached = true;
        stopFeedPoller();
        CodexAppServerClient c = client;
        client = null;
        if (c != null) {
            try { c.close(); } catch (Exception ignored) { }
        }
        McpServerBackend s = obsServer;
        obsServer = null;
        if (s != null) {
            try { s.stop(); } catch (Exception ignored) { }
        }
        threadId = null;
        activeTurnId = null;
        setState(State.DETACHED, "Detached");
    }

    // ==================================================================== ask for opinion

    /**
     * Ask the observer for an opinion. Runs a single turn whose text explicitly requests one, so
     * the standing instructions cause Codex to answer via {@code provide_opinion}. Never throws.
     */
    public void ask(String question) {
        CodexAppServerClient c = client;
        String tid = threadId;
        if (c == null || !c.isAlive() || tid == null) {
            transcript.appendNote("Cannot ask: observer is not attached.");
            return;
        }
        String q = (question == null || question.isBlank())
                ? "Please give your opinion on the conversation so far."
                : question.trim();
        transcript.appendNote("You asked: " + q);
        setState(State.THINKING, "Thinking…");

        ObjectNode params = CodexAppServerClient.obj();
        params.put("threadId", tid);
        params.set("input", CodexAppServerClient.textInput(
                "The human overseeing this session asks for your opinion. " + q
                        + "\n\nRespond by calling provide_opinion exactly once."));
        c.request("turn/start", params, 30_000).whenComplete((res, err) -> {
            if (err != null) {
                log.debug("[{}] ask turn/start failed: {}", obsId, err.toString());
                // Not fatal; the observer stays attached.
                if (!detached) setState(State.OBSERVING, "Observing · (ask failed)");
            }
        });
    }

    // ==================================================================== feed loop

    private void startFeedPoller() {
        stopFeedPoller();
        ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "codex-participant-feed-" + obsId);
            t.setDaemon(true);
            return t;
        });
        ex.scheduleWithFixedDelay(() -> feedOnce(false), FEED_POLL_MS, FEED_POLL_MS, TimeUnit.MILLISECONDS);
        feedPoller = ex;
    }

    private void stopFeedPoller() {
        ScheduledExecutorService ex = feedPoller;
        feedPoller = null;
        if (ex != null) ex.shutdownNow();
    }

    /** Read new Claude-transcript entries and inject them as observer context. Never throws. */
    private void feedOnce(boolean backfill) {
        try {
            CodexAppServerClient c = client;
            String tid = threadId;
            if (detached || c == null || !c.isAlive() || tid == null) return;

            Path file = ccSource.locate();
            if (file == null) return;

            Tail tail = ccSource.parseFrom(file, ccOffset, true);
            List<String> feedLines = new ArrayList<>();
            for (Entry e : tail.entries()) {
                String line = feedLine(e);
                if (line != null) feedLines.add(line);
            }
            ccOffset = tail.nextOffset();

            if (feedLines.isEmpty()) return;

            ArrayNode items = itemsFromFeed(feedLines);
            ObjectNode params = CodexAppServerClient.obj();
            params.put("threadId", tid);
            params.set("items", items);
            c.request("thread/inject_items", params, 10_000).whenComplete((r, err) -> {
                if (err != null) log.debug("[{}] inject_items failed: {}", obsId, err.toString());
            });

            for (String line : feedLines) transcript.appendContext(line);
        } catch (Exception e) {
            log.debug("[{}] feed pass error: {}", obsId, e.toString());
        }
    }

    /** Map a Claude entry to a one-line feed note, or null to skip verbose/noise kinds. */
    private String feedLine(Entry e) {
        if (e == null || e.kind() == null) return null;
        String text = e.text() == null ? "" : e.text().strip();
        switch (e.kind()) {
            case USER:
                return text.isEmpty() ? null : "User to Claude: " + text;
            case ASSISTANT:
                return text.isEmpty() ? null : "Claude: " + text;
            case TOOL_USE:
                String tn = e.toolName() == null ? "tool" : e.toolName();
                return "Claude used tool " + tn;
            default:
                return null; // skip THINKING, TOOL_RESULT, SUMMARY, SYSTEM, CHANNEL
        }
    }

    private ArrayNode itemsFromFeed(List<String> feedLines) {
        ArrayNode items = CodexAppServerClient.obj().arrayNode();
        for (String line : feedLines) {
            ObjectNode msg = items.addObject();
            msg.put("type", "message");
            msg.put("role", "user");
            ArrayNode content = msg.putArray("content");
            ObjectNode part = content.addObject();
            part.put("type", "input_text");
            part.put("text", line);
        }
        return items;
    }

    // ==================================================================== notifications / opinion

    /** Off-thread: translate observer notifications into transcript lines. Never throws. */
    private void onNotification(JsonNode node) {
        try {
            String method = node.path("method").asText("");
            JsonNode params = node.path("params");
            switch (method) {
                case "turn/started" -> {
                    activeTurnId = firstNonNull(params.path("turnId").asText(null),
                            params.path("turn").path("id").asText(null));
                    if (!detached) setState(State.THINKING, "Thinking…");
                }
                case "turn/completed" -> {
                    activeTurnId = null;
                    if (!detached) setState(State.OBSERVING, "Observing · caught up");
                }
                case "item/completed", "item/started" -> {
                    if (method.equals("item/completed")) mirrorItem(params.path("item"));
                }
                default -> { /* deltas opted out; other events ignored */ }
            }
        } catch (Exception e) {
            log.debug("[{}] notification map error: {}", obsId, e.toString());
        }
    }

    private void mirrorItem(JsonNode item) {
        if (item == null || item.isMissingNode()) return;
        String type = item.path("type").asText("");
        switch (type) {
            case "agentMessage" -> {
                String text = item.path("text").asText("");
                if (!text.isBlank()) transcript.appendAgentMessage(text);
            }
            case "reasoning" -> {
                String summary = item.path("summary").asText("");
                String content = item.path("content").asText("");
                String text = !summary.isBlank() ? summary : content;
                if (!text.isBlank()) transcript.appendReasoning(text);
            }
            case "mcpToolCall" -> {
                String tool = item.path("tool").asText("");
                if ("provide_opinion".equals(tool)) return; // shown via the sink instead
                String server = item.path("server").asText("");
                String args = item.path("arguments").toString();
                String label = server.isBlank() ? tool : server + "." + tool;
                transcript.appendToolUse(label, args, item.path("id").asText(null));
            }
            default -> { /* commandExecution etc. won't occur for a read-only observer */ }
        }
    }

    /** Called on the MCP request thread when Codex delivers an opinion. Never throws. */
    private void onOpinion(ProvideOpinionTool.Opinion op) {
        try {
            transcript.appendOpinion(op.text(), op.summary());
            activeTurnId = null;
            if (!detached) setState(State.OBSERVING, "Opinion received · observing");
        } catch (Exception e) {
            log.debug("[{}] opinion handling error: {}", obsId, e.toString());
        }
    }

    private void onFatal(String reason) {
        if (detached) return;
        transcript.appendNote("Observer connection ended: " + reason);
        setState(State.ERROR, "Disconnected: " + reason);
    }

    // ==================================================================== params / helpers

    private ObjectNode initializeParams() {
        ObjectNode p = CodexAppServerClient.obj();
        ObjectNode ci = p.putObject("clientInfo");
        ci.put("name", "headless_rider_codex_participant");
        ci.put("title", "HeadlessRider Codex Participant");
        ci.put("version", "1.0.0");
        ObjectNode caps = p.putObject("capabilities");
        // We render only lifecycle + completed items; opt out of token/delta spam.
        ArrayNode optOut = caps.putArray("optOutNotificationMethods");
        optOut.add("item/agentMessage/delta");
        optOut.add("item/reasoning/textDelta");
        optOut.add("item/reasoning/summaryTextDelta");
        optOut.add("item/reasoning/summaryPartAdded");
        return p;
    }

    private ObjectNode threadStartParams() {
        ObjectNode p = CodexAppServerClient.obj();
        p.put("cwd", ccWorkingDir.toString());
        p.put("sandbox", "read-only");
        p.put("baseInstructions", OBSERVER_PROMPT);
        return p;
    }

    private List<String> buildCommand(String mcpUrl) {
        // Rely on the "not valid TOML ⇒ literal string" rule so we need no quoting for url/mode.
        List<String> cmd = new ArrayList<>();
        cmd.add("cmd.exe");
        cmd.add("/c");
        cmd.add("codex");
        cmd.add("app-server");
        cmd.add("-c");
        cmd.add("mcp_servers.hr-obs.url=" + mcpUrl);
        cmd.add("-c");
        cmd.add("mcp_servers.hr-obs.default_tools_approval_mode=approve");
        cmd.add("--disable");
        cmd.add("shell_tool");
        cmd.add("--disable");
        cmd.add("unified_exec");
        return cmd;
    }

    private McpServerBackend startMcpServer(int port) throws Exception {
        McpBackendSettingsCfg settings = new McpBackendSettingsCfg() {
            @Override public int getMcpPort() { return port; }
            @Override public boolean isStandaloneMode() { return true; }
            @Override public boolean isAuthEnabled() { return false; }
        };
        McpServerBackend server = new McpServerBackend(settings, "CodexParticipantMcp", "1.0.0",
                "Read-only observer tools for a Codex participant");
        server.start();
        return server;
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (Exception e) {
            return 8400 + (int) (Math.random() * 500);
        }
    }

    private static String extractThreadId(JsonNode result) {
        if (result == null) return null;
        String direct = result.path("threadId").asText(null);
        if (direct != null && !direct.isBlank()) return direct;
        String nested = result.path("thread").path("id").asText(null);
        if (nested != null && !nested.isBlank()) return nested;
        return result.path("thread").path("sessionId").asText(null);
    }

    private void setState(State s, String status) {
        state.set(s);
        if (statusSink != null) {
            try { statusSink.accept(status); } catch (RuntimeException ignored) { }
        }
    }

    private void fail(String message) {
        transcript.appendNote(message);
        setState(State.ERROR, message);
        // Release partially-acquired resources without flipping to DETACHED status text.
        stopFeedPoller();
        CodexAppServerClient c = client;
        if (c != null) { try { c.close(); } catch (Exception ignored) { } }
        McpServerBackend srv = obsServer;
        if (srv != null) { try { srv.stop(); } catch (Exception ignored) { } }
    }

    private static String firstNonNull(String a, String b) {
        return (a != null && !a.isBlank()) ? a : b;
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        String m = t.getMessage();
        return m != null ? m : t.getClass().getSimpleName();
    }
}
