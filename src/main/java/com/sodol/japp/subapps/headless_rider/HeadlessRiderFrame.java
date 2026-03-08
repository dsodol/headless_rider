package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.japp.core.ContentFrame;
import com.sodol.japp.core.Globals;
import com.sodol.japp.core.PanelName;
import com.sodol.japp.core.Subapp;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.japp.core.swt.DS_SashForm;
import com.sodol.japp.shared.ChatInputArea;
import com.sodol.japp.webview2.DS_WebView2;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.CTabFolder;
import org.eclipse.swt.custom.CTabItem;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Label;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

public class HeadlessRiderFrame extends ContentFrame implements DS_SingleRowCfg {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper mapper = new ObjectMapper();

    private static final String EMPTY_MESSAGES_HTML = """
            <!DOCTYPE html>
            <html>
            <head><style>
                body { background: white; margin: 0; padding: 16px; font-family: -apple-system, sans-serif; font-size: 14px; }
                .msg { margin-bottom: 16px; }
                .role-user { font-weight: bold; color: #333; }
                .role-assistant { font-weight: bold; color: #6b46c1; }
                .role-error { font-weight: bold; color: #dc2626; }
                .cost { color: #888; font-size: 12px; margin-top: 8px; border-top: 1px solid #eee; padding-top: 8px; }
                .content { white-space: pre-wrap; margin-top: 4px; }
                #stream { white-space: pre-wrap; }
            </style></head>
            <body><div id="chat"></div>
            <script>
            function addMsg(role, roleClass, text) {
                var d = document.createElement('div');
                d.className = 'msg';
                var r = document.createElement('span');
                r.className = roleClass;
                r.textContent = role;
                d.appendChild(r);
                var c = document.createElement('div');
                c.className = 'content';
                c.textContent = text;
                d.appendChild(c);
                document.getElementById('chat').appendChild(d);
                window.scrollTo(0, document.body.scrollHeight);
            }
            function startStream() {
                var d = document.createElement('div');
                d.className = 'msg';
                var r = document.createElement('span');
                r.className = 'role-assistant';
                r.textContent = 'Claude:';
                d.appendChild(r);
                var c = document.createElement('div');
                c.className = 'content';
                var s = document.createElement('span');
                s.id = 'stream';
                c.appendChild(s);
                d.appendChild(c);
                document.getElementById('chat').appendChild(d);
                window.scrollTo(0, document.body.scrollHeight);
            }
            function appendDelta(text) {
                var s = document.getElementById('stream');
                if (s) { s.textContent += text; window.scrollTo(0, document.body.scrollHeight); }
            }
            function endStream() {
                var s = document.getElementById('stream');
                if (s) s.removeAttribute('id');
            }
            function addCost(text) {
                var d = document.createElement('div');
                d.className = 'cost';
                d.textContent = text;
                document.getElementById('chat').appendChild(d);
            }
            </script>
            </body>
            </html>
            """;

    private static final String EMPTY_RAW_HTML = """
            <!DOCTYPE html>
            <html>
            <head><style>
                body { background: white; color: #333; margin: 0; padding: 16px; font-family: monospace; font-size: 12px; }
                .line { margin-bottom: 6px; padding: 4px 8px; border-left: 3px solid #ddd; }
                .line-input { border-left-color: #4a90d9; background: #f0f6ff; }
                .line-output { border-left-color: #aaa; }
                pre { margin: 0; white-space: pre-wrap; word-wrap: break-word; }
            </style></head>
            <body><div id="raw"></div>
            <script>
            function addRaw(json, isInput) {
                var d = document.createElement('div');
                d.className = 'line ' + (isInput ? 'line-input' : 'line-output');
                var pre = document.createElement('pre');
                try {
                    pre.textContent = JSON.stringify(JSON.parse(json), null, 2);
                } catch(e) {
                    pre.textContent = json;
                }
                d.appendChild(pre);
                document.getElementById('raw').appendChild(d);
                window.scrollTo(0, document.body.scrollHeight);
            }
            </script>
            </body>
            </html>
            """;

    @DS_ORM protected String frameUuid;
    @DS_ORM protected int displayNumber;
    @DS_ORM protected String chatName;
    @DS_ORM protected String workingDirectory;
    @DS_ORM protected int sashWeightTop = 75;
    @DS_ORM protected int sashWeightBottom = 25;

    private static final String CHATS_DIR = "data_runtime/headless_rider_chats";

    private ClaudeCodeSession session;
    private Path sessionFile;
    private List<String> storedLines;
    private DS_WebView2 messagesWebView;
    private DS_WebView2 rawWebView;
    private ChatInputArea inputArea;
    private DS_SashForm sashForm;
    private Label statusLabel;
    private Button stopButton;
    private boolean messagesReady;
    private boolean rawReady;
    private long thinkingStartMs;
    private boolean thinkingTimerActive;

    public HeadlessRiderFrame(Subapp owner) {
        super(owner);
    }

    public String getFrameUuid() { return frameUuid; }
    public void setFrameUuid(String frameUuid) { this.frameUuid = frameUuid; }
    public int getDisplayNumber() { return displayNumber; }
    public void setDisplayNumber(int displayNumber) { this.displayNumber = displayNumber; }
    public String getChatName() { return chatName; }
    public void setChatName(String chatName) { this.chatName = chatName; }
    public String getWorkingDirectory() { return workingDirectory; }
    public void setWorkingDirectory(String workingDirectory) { this.workingDirectory = workingDirectory; }
    public String getSessionFileName() { return sessionFile != null ? sessionFile.getFileName().toString() : null; }

    @Override
    public String getTitle() {
        return chatName != null ? chatName : "Chat #" + displayNumber;
    }

    @Override
    public PanelName getDefaultPanel() {
        return PanelName.CENTER_LEFT;
    }

    @Override
    public void createContent() {
        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        layout.verticalSpacing = 0;
        setLayout(layout);

        // Session file
        Path wd = workingDirectory != null ? Path.of(workingDirectory) : getApp().getWorkingDirectory();
        Path chatsDir = getApp().getWorkingDirectory().resolve(CHATS_DIR);
        sessionFile = resolveSessionFile(chatsDir, frameUuid);
        boolean resume = false;

        if (sessionFile != null && Files.exists(sessionFile)) {
            // Existing session — check if messages were sent
            try {
                storedLines = Files.readAllLines(sessionFile, StandardCharsets.UTF_8);
                resume = storedLines.size() > 1; // more than just the header
            } catch (IOException e) {
                log.error("Failed to read session file: {}", sessionFile, e);
                storedLines = null;
            }
        } else {
            // New session — create the file with header
            sessionFile = createSessionFile(chatsDir, frameUuid);
        }

        session = new ClaudeCodeSession(wd, frameUuid, resume, sessionFile);

        // Toolbar
        Composite toolbar = new Composite(this, SWT.BORDER);
        toolbar.setLayout(new GridLayout(1, false));
        toolbar.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        Label wdLabel = new Label(toolbar, SWT.NONE);
        wdLabel.setText(wd.toString());
        wdLabel.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        // Main sash: tabs on top, input on bottom
        sashForm = new DS_SashForm(this, SWT.VERTICAL);
        sashForm.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        // Tab folder
        CTabFolder tabFolder = new CTabFolder(sashForm, SWT.TOP);
        tabFolder.setSimple(true);

        // Messages tab
        CTabItem messagesTab = new CTabItem(tabFolder, SWT.NONE);
        messagesTab.setText("Messages");
        messagesWebView = new DS_WebView2(tabFolder, SWT.NONE);
        messagesTab.setControl(messagesWebView);
        messagesWebView.onReady(() -> {
            if (!isDisposed() && !messagesWebView.isDisposed()) {
                getDisplay().asyncExec(() -> {
                    messagesWebView.navigateToString(EMPTY_MESSAGES_HTML);
                    messagesReady = true;
                    replayStoredMessages();
                });
            }
        });

        // Raw tab
        CTabItem rawTab = new CTabItem(tabFolder, SWT.NONE);
        rawTab.setText("Raw");
        rawWebView = new DS_WebView2(tabFolder, SWT.NONE);
        rawTab.setControl(rawWebView);
        rawWebView.onReady(() -> {
            if (!isDisposed() && !rawWebView.isDisposed()) {
                getDisplay().asyncExec(() -> {
                    rawWebView.navigateToString(EMPTY_RAW_HTML);
                    rawReady = true;
                    replayStoredRawLines();
                });
            }
        });

        tabFolder.setSelection(0);

        // Input area
        inputArea = new ChatInputArea(sashForm, SWT.NONE, getApp());
        inputArea.setSendListener(this::sendMessage);

        sashForm.setWeights(new int[]{sashWeightTop, sashWeightBottom});

        // Status bar
        Composite statusBar = new Composite(this, SWT.BORDER);
        GridLayout statusLayout = new GridLayout(2, false);
        statusLayout.marginWidth = 4;
        statusLayout.marginHeight = 2;
        statusBar.setLayout(statusLayout);
        statusBar.setLayoutData(new GridData(SWT.FILL, SWT.BOTTOM, true, false));

        statusLabel = new Label(statusBar, SWT.NONE);
        statusLabel.setText("Ready");
        statusLabel.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        stopButton = new Button(statusBar, SWT.PUSH);
        stopButton.setText("Stop");
        stopButton.setVisible(false);
        GridData stopData = new GridData(SWT.RIGHT, SWT.CENTER, false, false);
        stopData.exclude = true;
        stopButton.setLayoutData(stopData);
        stopButton.addListener(SWT.Selection, e -> {
            session.cancel();
            stopThinking();
            setStatus("Cancelled");
        });

        log.info("Created HeadlessRiderFrame '{}'", getTitle());
    }

    private void sendMessage() {
        String text = inputArea.getText();
        if (text == null || text.trim().isEmpty()) return;

        inputArea.clearAndFocus();
        startThinking();

        appendUserMessage(text);
        appendRawLine("{\"type\":\"input\",\"prompt\":" + toJs(text) + "}", true);
        startAssistantStream();

        session.send(text, "sonnet", false, null, new ClaudeCodeSession.Callbacks() {
            @Override
            public void onRawLine(String line) {
                getDisplay().asyncExec(() -> appendRawLine(line, false));
            }

            @Override
            public void onStreamDelta(String delta) {
                getDisplay().asyncExec(() -> appendStreamDelta(delta));
            }

            @Override
            public void onAssistantMessage(JsonNode message) {
                getDisplay().asyncExec(() -> finalizeAssistantStream());
            }

            @Override
            public void onToolResult(JsonNode message) {
            }

            @Override
            public void onSessionId(String sid) {
            }

            @Override
            public void onResult(JsonNode result) {
                getDisplay().asyncExec(() -> {
                    stopThinking();
                    double cost = result.path("total_cost_usd").asDouble(0);
                    int turns = result.path("num_turns").asInt(0);
                    String summary = String.format("$%.4f | %d turn%s", cost, turns, turns == 1 ? "" : "s");
                    appendCostSummary(summary);
                    setStatus(String.format("Ready | Last: %s", summary));
                });
            }

            @Override
            public void onDone() {
                getDisplay().asyncExec(() -> stopThinking());
            }

            @Override
            public void onError(String error) {
                getDisplay().asyncExec(() -> {
                    stopThinking();
                    appendError(error);
                    setStatus("Error");
                });
            }
        });
    }

    // =========================================================================
    // WebView2 message rendering
    // =========================================================================

    private void appendUserMessage(String text) {
        if (!messagesReady || messagesWebView.isDisposed()) return;
        messagesWebView.executeScript("addMsg('You:', 'role-user', " + toJs(text) + ")", null);
    }

    private void startAssistantStream() {
        if (!messagesReady || messagesWebView.isDisposed()) return;
        messagesWebView.executeScript("startStream()", null);
    }

    private void appendStreamDelta(String text) {
        if (!messagesReady || messagesWebView.isDisposed()) return;
        messagesWebView.executeScript("appendDelta(" + toJs(text) + ")", null);
    }

    private void finalizeAssistantStream() {
        if (!messagesReady || messagesWebView.isDisposed()) return;
        messagesWebView.executeScript("endStream()", null);
    }

    private void appendCostSummary(String summary) {
        if (!messagesReady || messagesWebView.isDisposed()) return;
        messagesWebView.executeScript("addCost(" + toJs(summary) + ")", null);
    }

    private void appendError(String error) {
        if (!messagesReady || messagesWebView.isDisposed()) return;
        messagesWebView.executeScript("addMsg('Error:', 'role-error', " + toJs(error) + ")", null);
    }

    private void appendRawLine(String line, boolean isInput) {
        if (!rawReady || rawWebView.isDisposed()) return;
        rawWebView.executeScript("addRaw(" + toJs(line) + "," + isInput + ")", null);
    }

    // =========================================================================
    // Session file
    // =========================================================================

    private Path resolveSessionFile(Path chatsDir, String uuid) {
        if (uuid == null || !Files.isDirectory(chatsDir)) return null;
        try (var stream = Files.list(chatsDir)) {
            return stream
                    .filter(p -> p.getFileName().toString().endsWith("_" + uuid + ".json"))
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            log.error("Failed to scan chats dir: {}", chatsDir, e);
            return null;
        }
    }

    private Path createSessionFile(Path chatsDir, String uuid) {
        try {
            Files.createDirectories(chatsDir);
            String timestamp = LocalDateTime.now().format(Globals.FILENAME_TIMESTAMP_FORMAT);
            Path file = chatsDir.resolve(timestamp + "_" + uuid + ".json");
            String header = mapper.writeValueAsString(mapper.createObjectNode()
                    .put("sessionId", uuid)
                    .put("chatName", chatName)
                    .put("workingDirectory", workingDirectory)
                    .put("createdAt", LocalDateTime.now().format(Globals.TIMESTAMP_FORMAT)));
            Files.writeString(file, header + "\n", StandardCharsets.UTF_8);
            log.info("Created session file: {}", file);
            return file;
        } catch (Exception e) {
            log.error("Failed to create session file", e);
            return null;
        }
    }

    // =========================================================================
    // Replay stored messages
    // =========================================================================

    private void replayStoredMessages() {
        if (storedLines == null || storedLines.size() <= 1) return;

        for (int i = 1; i < storedLines.size(); i++) {
            String line = storedLines.get(i);
            if (line.isBlank()) continue;

            try {
                JsonNode node = mapper.readTree(line);

                // User prompt
                if (node.has("role") && "user".equals(node.path("role").asText())) {
                    appendUserMessage(node.path("text").asText(""));
                    continue;
                }

                String type = node.path("type").asText("");
                switch (type) {
                    case "assistant" -> {
                        // Extract text from message.content array
                        JsonNode content = node.path("message").path("content");
                        StringBuilder sb = new StringBuilder();
                        if (content.isArray()) {
                            for (JsonNode block : content) {
                                if ("text".equals(block.path("type").asText())) {
                                    if (!sb.isEmpty()) sb.append("\n");
                                    sb.append(block.path("text").asText(""));
                                }
                            }
                        }
                        if (!sb.isEmpty()) {
                            appendUserMessage("Claude:", "role-assistant", sb.toString());
                        }
                    }
                    case "result" -> {
                        double cost = node.path("total_cost_usd").asDouble(0);
                        int turns = node.path("num_turns").asInt(0);
                        String summary = String.format("$%.4f | %d turn%s", cost, turns, turns == 1 ? "" : "s");
                        appendCostSummary(summary);
                    }
                    // system, stream_event — skip
                }
            } catch (Exception e) {
                log.warn("Failed to parse stored line for replay: {}", line, e);
            }
        }

        messagesWebView.executeScript("window.scrollTo(0, document.body.scrollHeight)", null);
        freeStoredLinesIfDone();
    }

    private void replayStoredRawLines() {
        if (storedLines == null || storedLines.size() <= 1) return;

        for (int i = 1; i < storedLines.size(); i++) {
            String line = storedLines.get(i);
            if (line.isBlank()) continue;

            try {
                JsonNode node = mapper.readTree(line);
                boolean isInput = node.has("role") && "user".equals(node.path("role").asText());
                appendRawLine(line, isInput);
            } catch (Exception e) {
                appendRawLine(line, false);
            }
        }

        freeStoredLinesIfDone();
    }

    private void freeStoredLinesIfDone() {
        if (messagesReady && rawReady) {
            storedLines = null;
        }
    }

    private void appendUserMessage(String role, String roleClass, String text) {
        if (!messagesReady || messagesWebView.isDisposed()) return;
        messagesWebView.executeScript("addMsg(" + toJs(role) + "," + toJs(roleClass) + "," + toJs(text) + ")", null);
    }

    // =========================================================================
    // Session management
    // =========================================================================

    private void startThinking() {
        thinkingStartMs = System.currentTimeMillis();
        thinkingTimerActive = true;

        // Show stop button
        stopButton.setVisible(true);
        ((GridData) stopButton.getLayoutData()).exclude = false;
        stopButton.getParent().layout(true);

        setStatus("Thinking... 0s");
        getDisplay().timerExec(1000, this::tickThinking);
    }

    private void stopThinking() {
        thinkingTimerActive = false;

        // Hide stop button
        if (stopButton != null && !stopButton.isDisposed()) {
            stopButton.setVisible(false);
            ((GridData) stopButton.getLayoutData()).exclude = true;
            stopButton.getParent().layout(true);
        }
    }

    private void tickThinking() {
        if (!thinkingTimerActive || isDisposed()) return;
        long elapsed = (System.currentTimeMillis() - thinkingStartMs) / 1000;
        setStatus("Thinking... " + elapsed + "s");
        getDisplay().timerExec(1000, this::tickThinking);
    }

    private void setStatus(String text) {
        if (statusLabel != null && !statusLabel.isDisposed()) {
            statusLabel.setText(text);
            statusLabel.getParent().layout(true);
        }
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    @Override
    public void saveInnerUISettings() {
        if (sashForm != null && !sashForm.isDisposed()) {
            int[] weights = sashForm.getWeights();
            if (weights.length == 2) {
                sashWeightTop = weights[0];
                sashWeightBottom = weights[1];
            }
        }
        saveCfg();
    }

    @Override
    public void handleCloseRequest() {
        if (session != null) {
            session.cancel();
        }
        getOwnerSubapp().onFrameClosed(this);
        getApp().removeFrame(this);
    }

    // =========================================================================
    // Utility
    // =========================================================================

    /**
     * Encode a Java string as a JavaScript string literal using Jackson.
     * Returns a quoted, properly escaped string like {@code "hello \"world\""}.
     */
    private static String toJs(String s) {
        try {
            return mapper.writeValueAsString(s);
        } catch (JsonProcessingException e) {
            log.error("Failed to encode string for JS", e);
            return "\"\"";
        }
    }
}
