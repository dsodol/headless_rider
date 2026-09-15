package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.core.App;
import com.sodol.japp.core.ContentFrame;
import com.sodol.japp.core.FontDataCfg;
import com.sodol.japp.core.FrameStateTransition;
import com.sodol.japp.core.Globals;
import com.sodol.japp.core.PanelName;
import com.sodol.japp.core.Subapp;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.japp.core.swt.DS_SashForm;
import com.sodol.japp.shared.Blurb;
import com.sodol.japp.shared.BlurbDialog;
import com.sodol.japp.shared.BlurbStore;
import com.sodol.japp.shared.ChatInputArea;
import com.sodol.japp.subapps.default_subapp.snippets.SnippetsFrame;
import com.sodol.japp.webview2.DS_WebView2;
import com.vladsch.flexmark.ext.gfm.strikethrough.StrikethroughSubscriptExtension;
import com.vladsch.flexmark.ext.gfm.tasklist.TaskListExtension;
import com.vladsch.flexmark.ext.tables.TablesExtension;
import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.data.MutableDataSet;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.CTabFolder;
import org.eclipse.swt.custom.CTabItem;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.eclipse.swt.widgets.DirectoryDialog;

public class HeadlessRiderFrame extends ContentFrame implements DS_SingleRowCfg {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper mapper = new ObjectMapper();

    // "default" means: pass no --model flag, let Claude Code use its configured default.
    // Package-visible: NewChatDialog and ClaudeCodeUiFrame reuse the same list.
    static final String[] MODELS = {"default", "opus[1m]", "sonnet[1m]", "opus", "sonnet", "haiku"};
    private static final String DEFAULT_MODEL = "default";

    private static final String BLURBS_FILE = "hr_blurbs.json";

    private static final String[] PERMISSION_MODES = {"default", "acceptEdits", "plan", "bypassPermissions"};
    private static final String DEFAULT_PERMISSION_MODE = "acceptEdits";

    // Flexmark markdown parser and HTML renderer (thread-safe, reusable)
    private static final Parser mdParser;
    private static final HtmlRenderer mdRenderer;
    static {
        MutableDataSet options = new MutableDataSet();
        options.set(Parser.EXTENSIONS, List.of(
                TablesExtension.create(),
                StrikethroughSubscriptExtension.create(),
                TaskListExtension.create()
        ));
        options.set(HtmlRenderer.ESCAPE_HTML, true);
        // Chat/LLM text uses single newlines as meaningful line breaks (e.g. stacked
        // list items like "(i)/(ii)/(iii)"). CommonMark's default soft break renders a
        // bare "\n" that the browser collapses to a space, flattening such text into one
        // line. Emit <br> instead (GitHub-comment "breaks: true" behavior).
        options.set(HtmlRenderer.SOFT_BREAK, "<br />\n");
        mdParser = Parser.builder(options).build();
        mdRenderer = HtmlRenderer.builder(options).build();
    }

    private static final String MESSAGES_FONT_PLACEHOLDER = "/*FONT*/";
    private static final String MESSAGES_CODE_FONT_PLACEHOLDER = "/*CODE_FONT*/";
    private static final String MESSAGES_HTML_TEMPLATE = """
            <!DOCTYPE html>
            <html>
            <head><style>
                body { background: white; margin: 0; padding: 16px; /*FONT*/ }
                .msg { margin-bottom: 16px; padding: 10px 14px; border-radius: 6px; }
                .msg-user { background: #ffffff; }
                .msg-assistant { background: #fafafa; }
                .msg-error { background: #fff5f5; }
                .role-user { font-weight: bold; color: #333; }
                .role-assistant { font-weight: bold; color: #6b46c1; }
                .role-error { font-weight: bold; color: #dc2626; }
                .role-tool { font-weight: bold; color: #1a73e8; }
                .cost { color: #888; font-size: 0.85em; margin-top: 8px; border-top: 1px solid #eee; padding-top: 8px; }
                .msg-header { cursor: pointer; user-select: none; }
                .msg-header:hover { opacity: 0.8; }
                .msg-toggle { display: inline; font-size: 0.8em; margin-right: 4px; }
                .content { margin-top: 4px; }
                .content-plain { white-space: pre-wrap; margin-top: 4px; }
                #stream { white-space: pre-wrap; }
                /* Markdown rendered elements */
                .content code { background: #f6f8fa; padding: 2px 6px; border-radius: 3px; /*CODE_FONT*/ font-size: 85%; }
                .content pre { background: #f6f8fa; padding: 16px; overflow-x: auto; border-radius: 6px; line-height: 1.45; }
                .content pre code { background: none; padding: 0; }
                .content blockquote { border-left: 4px solid #dfe2e5; margin: 0; padding: 0 16px; color: #6a737d; }
                .content h1, .content h2 { border-bottom: 1px solid #eaecef; padding-bottom: 0.3em; }
                .content h1 { font-size: 1.6em; } .content h2 { font-size: 1.3em; } .content h3 { font-size: 1.1em; }
                .content table { border-collapse: collapse; margin: 8px 0; }
                .content th, .content td { border: 1px solid #dfe2e5; padding: 6px 13px; }
                .content tr:nth-child(2n) { background: #f6f8fa; }
                .content ul, .content ol { padding-left: 2em; }
                .content p { margin: 0.5em 0; }
                .content del { color: #6a737d; }
                .tool-block { margin: 8px 0; border: 1px solid #e0e0e0; border-radius: 4px; background: #fafafa; }
                .tool-header { padding: 6px 10px; cursor: pointer; color: #1a73e8; font-weight: bold; }
                .tool-header:hover { background: #f0f0f0; }
                .tool-body { padding: 8px 10px; border-top: 1px solid #e0e0e0; margin: 0; white-space: pre-wrap; max-height: 400px; overflow-y: auto; font-size: 0.9em; }
                .tool-result { margin-top: 8px; padding-top: 8px; border-top: 1px dashed #ccc; }
                .tool-error { color: #dc2626; }
                .tool-meta { color: #888; font-size: 0.75em; padding: 4px 10px; }
                .task-status { color: #888; font-size: 0.85em; font-style: italic; padding: 4px 0; }
                .msg-meta { color: #888; font-size: 0.75em; font-weight: normal; margin-top: 6px; }
            </style>
            <style id="codeFontStyle"></style></head>
            <body><div id="chat"></div>
            <script>
            var _stickyThreshold = 24;
            function _atBottom() {
                return (window.innerHeight + window.scrollY) >= (document.body.scrollHeight - _stickyThreshold);
            }
            function _maybeScroll(stick) {
                if (stick) window.scrollTo(0, document.body.scrollHeight);
            }
            function _toggleMsg(header) {
                var c = header.nextElementSibling;
                var t = header.querySelector('.msg-toggle');
                if (c.style.display === 'none') {
                    c.style.display = '';
                    t.textContent = '\\u25bc ';
                } else {
                    c.style.display = 'none';
                    t.textContent = '\\u25b6 ';
                }
            }
            function collapseAll() {
                var hs = document.querySelectorAll('.msg:not(.msg-user) > .msg-header');
                for (var i = 0; i < hs.length; i++) {
                    if (hs[i].nextElementSibling.style.display !== 'none') _toggleMsg(hs[i]);
                }
            }
            function expandAll() {
                var hs = document.querySelectorAll('.msg-header');
                for (var i = 0; i < hs.length; i++) {
                    if (hs[i].nextElementSibling.style.display === 'none') _toggleMsg(hs[i]);
                }
            }
            function _mkMsg(role, roleClass, collapsed, meta) {
                var d = document.createElement('div');
                d.className = 'msg msg-' + roleClass.replace('role-', '');
                var h = document.createElement('div');
                h.className = 'msg-header';
                h.onclick = function() { _toggleMsg(this); };
                var t = document.createElement('span');
                t.className = 'msg-toggle';
                t.textContent = collapsed ? '\\u25b6 ' : '\\u25bc ';
                h.appendChild(t);
                var r = document.createElement('span');
                r.className = roleClass;
                r.textContent = role;
                h.appendChild(r);
                d.appendChild(h);
                var c = document.createElement('div');
                c.className = 'content';
                if (collapsed) c.style.display = 'none';
                d.appendChild(c);
                if (meta) {
                    var mt = document.createElement('div');
                    mt.className = 'msg-meta';
                    mt.textContent = meta;
                    d.appendChild(mt);
                }
                return {root: d, content: c};
            }
            function addMsg(role, roleClass, text, collapsed, meta) {
                var stick = _atBottom();
                var m = _mkMsg(role, roleClass, !!collapsed, meta);
                m.content.style.whiteSpace = 'pre-wrap';
                m.content.textContent = text;
                document.getElementById('chat').appendChild(m.root);
                _maybeScroll(stick);
                return m.root;
            }
            function addMsgHtml(role, roleClass, html, collapsed, meta) {
                var stick = _atBottom();
                var m = _mkMsg(role, roleClass, !!collapsed, meta);
                m.content.innerHTML = html;
                document.getElementById('chat').appendChild(m.root);
                _maybeScroll(stick);
                return m.root;
            }
            // Stable item updates for database transcripts and live app-server events.
            var _transcriptItems = Object.create(null);
            function upsertTranscriptItem(id, render) {
                var stick = _atBottom();
                var scrollX = window.scrollX, scrollY = window.scrollY;
                var old = _transcriptItems[id];
                var parent = old && old.parentNode;
                var body = old && old.querySelector('.content, .tool-body');
                var hidden = body && body.style.display === 'none';
                // A tool update replaces its input while retaining already-rendered output.
                var results = old ? Array.from(old.querySelectorAll('.tool-result')) : [];
                var current = render();
                if (!current) return;
                _transcriptItems[id] = current;
                if (parent && parent.isConnected) parent.replaceChild(current, old);
                else if (old) old.remove();
                body = current.querySelector('.content, .tool-body');
                if (old && body && (body.style.display === 'none') !== !!hidden) {
                    var header = current.querySelector('.msg-header, .tool-header');
                    if (header) header.click();
                }
                var toolBody = current.querySelector('.tool-body');
                if (toolBody) results.forEach(function(result) { toolBody.appendChild(result); });
                if (stick) _maybeScroll(true);
                else window.scrollTo(scrollX, scrollY);
            }
            function startStream(meta) {
                var stick = _atBottom();
                var m = _mkMsg('Claude:', 'role-assistant', false, meta);
                var s = document.createElement('span');
                s.id = 'stream';
                m.content.style.whiteSpace = 'pre-wrap';
                m.content.appendChild(s);
                document.getElementById('chat').appendChild(m.root);
                _maybeScroll(stick);
            }
            function appendDelta(text) {
                var s = document.getElementById('stream');
                if (s) {
                    var stick = _atBottom();
                    s.textContent += text;
                    _maybeScroll(stick);
                }
            }
            function endStream() {
                var s = document.getElementById('stream');
                if (s) s.removeAttribute('id');
            }
            function endStreamHtml(html) {
                var s = document.getElementById('stream');
                if (s) {
                    var stick = _atBottom();
                    var c = s.parentElement;
                    c.innerHTML = html;
                    c.style.whiteSpace = '';
                    _maybeScroll(stick);
                }
            }
            function addCost(text) {
                var d = document.createElement('div');
                d.className = 'cost';
                d.textContent = text;
                document.getElementById('chat').appendChild(d);
            }
            function toolSummary(name, inp) {
                function trunc(s, n) { return s.length > n ? s.substring(0, n) + '...' : s; }
                try {
                    var o = (typeof inp === 'string') ? JSON.parse(inp) : inp;
                    switch (name) {
                        case 'Read': case 'Write': case 'Edit':
                            if (o.file_path) return name + ' ' + o.file_path;
                            break;
                        case 'Glob':
                            var s = name + ' ' + (o.pattern || '');
                            if (o.path) s += ' in ' + o.path;
                            return s;
                        case 'Grep':
                            var s = name + ' "' + (o.pattern || '') + '"';
                            if (o.glob) s += ' ' + o.glob;
                            if (o.path) s += ' in ' + o.path;
                            return s;
                        case 'Bash':
                            if (o.command) return name + ' ' + trunc(o.command, 80);
                            break;
                        case 'Agent':
                            if (o.description) return name + ' ' + trunc(o.description, 80);
                            if (o.prompt) return name + ' ' + trunc(o.prompt, 80);
                            break;
                        case 'WebFetch':
                            if (o.url) return name + ' ' + o.url;
                            break;
                        case 'WebSearch':
                            if (o.query) return name + ' ' + o.query;
                            break;
                        case 'Skill':
                            if (o.skill) return name + ' ' + o.skill;
                            break;
                        default:
                            if (name.startsWith('mcp__')) {
                                var parts = name.split('__');
                                var short = parts.length >= 3 ? parts[2] : parts[parts.length - 1];
                                var first = '';
                                for (var k in o) { if (typeof o[k] === 'string' && o[k]) { first = ' ' + trunc(o[k], 60); break; } }
                                return short + first;
                            }
                    }
                } catch(e) {}
                return name;
            }
            function addToolUse(toolName, inputJson, toolUseId, meta) {
                var d = document.createElement('div');
                d.className = 'tool-block';
                d.id = 'tool-' + toolUseId;
                var label = toolSummary(toolName, inputJson);
                var header = document.createElement('div');
                header.className = 'tool-header';
                header.textContent = '\\u25b6 ' + label;
                header.onclick = function() {
                    var body = this.nextElementSibling;
                    if (body.style.display === 'none') {
                        body.style.display = 'block';
                        this.textContent = '\\u25bc ' + label;
                    } else {
                        body.style.display = 'none';
                        this.textContent = '\\u25b6 ' + label;
                    }
                };
                d.appendChild(header);
                var body = document.createElement('pre');
                body.className = 'tool-body';
                body.style.display = 'none';
                try { body.textContent = 'Input: ' + JSON.stringify(JSON.parse(inputJson), null, 2); }
                catch(e) { body.textContent = 'Input: ' + inputJson; }
                d.appendChild(body);
                if (meta) {
                    var mt = document.createElement('div');
                    mt.className = 'tool-meta';
                    mt.textContent = meta;
                    d.appendChild(mt);
                }
                var stick = _atBottom();
                document.getElementById('chat').appendChild(d);
                _maybeScroll(stick);
                return d;
            }
            function addToolResult(toolUseId, resultText, isError, meta) {
                var block = document.getElementById('tool-' + toolUseId);
                if (block) {
                    var body = block.querySelector('.tool-body');
                    var sep = document.createElement('div');
                    sep.className = 'tool-result' + (isError ? ' tool-error' : '');
                    sep.textContent = resultText;
                    if (meta) {
                        var mt = document.createElement('div');
                        mt.className = 'tool-meta';
                        mt.textContent = meta;
                        sep.appendChild(mt);
                    }
                    body.appendChild(sep);
                    return sep;
                } else {
                    return addMsg('Tool Result:', 'role-tool', resultText, false, meta);
                }
            }
            function addTaskStatus(text) {
                var stick = _atBottom();
                var d = document.createElement('div');
                d.className = 'task-status';
                d.textContent = text;
                document.getElementById('chat').appendChild(d);
                _maybeScroll(stick);
            }
            </script>
            </body>
            </html>
            """;

    private static final String RAW_FONT_PLACEHOLDER = "/*RAW_FONT*/";
    private static final String RAW_HTML_TEMPLATE = """
            <!DOCTYPE html>
            <html>
            <head><style>
                body { background: white; color: #333; margin: 0; padding: 16px; /*RAW_FONT*/ }
                .line { margin-bottom: 6px; padding: 4px 8px; border-left: 3px solid #ddd; }
                .line-input { border-left-color: #4a90d9; background: #f0f6ff; }
                .line-output { border-left-color: #aaa; }
                pre { margin: 0; white-space: pre-wrap; word-wrap: break-word; }
            </style></head>
            <body><div id="raw"></div>
            <script>
            var _stickyThreshold = 24;
            function _atBottom() {
                return (window.innerHeight + window.scrollY) >= (document.body.scrollHeight - _stickyThreshold);
            }
            function _maybeScroll(stick) {
                if (stick) window.scrollTo(0, document.body.scrollHeight);
            }
            function addRaw(json, isInput) {
                var stick = _atBottom();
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
                _maybeScroll(stick);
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


    private String systemPrompt;
    private String initialPrompt;
    private String model = DEFAULT_MODEL;
    private String permissionMode = DEFAULT_PERMISSION_MODE;
    private boolean debug = false; // pass the CLI's --debug flag (CC writes its own debug log)
    private boolean appendSystemPrompt; // false = replace (--system-prompt-file)
    private boolean isNewSession;
    private ClaudeCodeSession session;
    private Path sessionFile;
    private List<String> storedLines;
    private DS_WebView2 messagesWebView;
    private DS_WebView2 rawWebView;
    private ChatInputAreaWithAttachments inputArea;
    // Regular pickup of the input draft, so a crash/close never loses typed text; also the
    // source for the input area's "Message history" button (see InputBackupDialog).
    private InputBackupStore inputBackup;
    private DS_SashForm sashForm;
    private Label statusLabel;
    private Button stopButton;
    private boolean messagesReady;
    private boolean rawReady;
    private List<Runnable> pendingMessages = new ArrayList<>();
    private final Set<String> renderedToolUseIds = new HashSet<>();
    private long thinkingStartMs;
    private boolean thinkingTimerActive;
    private boolean streamActive;
    private StringBuilder streamBuffer;

    // Token stats
    private long totalContextTokens;
    private long totalOutputTokens;
    private long contextWindow;

    // MCP config
    private SessionMcpConfig mcpConfig;
    private Path mcpConfigFile;
    private Path mcpCliConfigFile; // temp file for --mcp-config
    private org.eclipse.swt.widgets.List dirList;
    private List<String> defaultMcpDirsToSeed;

    public HeadlessRiderFrame(Subapp owner) {
        super(owner);
    }

    public String getFrameUuid() { return frameUuid; }
    public void setFrameUuid(String frameUuid) { this.frameUuid = frameUuid; }
    public int getDisplayNumber() { return displayNumber; }
    public void setDisplayNumber(int displayNumber) { this.displayNumber = displayNumber; }
    public String getChatName() { return chatName; }
    public void setChatName(String chatName) {
        this.chatName = chatName;
        updateTabText();
    }
    public String getWorkingDirectory() { return workingDirectory; }
    public void setWorkingDirectory(String workingDirectory) { this.workingDirectory = workingDirectory; }
    public String getSessionFileName() { return sessionFile != null ? sessionFile.getFileName().toString() : null; }
    public String getSystemPrompt() { return systemPrompt; }
    public void setSystemPrompt(String systemPrompt) { this.systemPrompt = systemPrompt; }
    public String getInitialPrompt() { return initialPrompt; }
    public void setInitialPrompt(String initialPrompt) { this.initialPrompt = initialPrompt; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public String getPermissionMode() { return permissionMode; }
    public void setPermissionMode(String permissionMode) { this.permissionMode = permissionMode; }
    public boolean isDebug() { return debug; }
    public void setDebug(boolean debug) { this.debug = debug; }
    public void setAppendSystemPrompt(boolean appendSystemPrompt) { this.appendSystemPrompt = appendSystemPrompt; }
    public void setDefaultMcpDirsToSeed(List<String> dirs) { this.defaultMcpDirsToSeed = dirs; }

    @Override
    public String getTitle() {
        String name = chatName != null ? chatName : "Chat";
        String proj = projectName();
        return proj.isEmpty() ? ("#" + displayNumber + " " + name) : (proj + " #" + displayNumber + " " + name);
    }

    /** Working-directory folder name, used as the project label in the title; "" if unknown. */
    private String projectName() {
        if (workingDirectory == null) return "";
        Path leaf = Path.of(workingDirectory).getFileName();
        return leaf != null ? leaf.toString() : workingDirectory;
    }

    @Override
    public PanelName getDefaultPanel() {
        return PanelName.CENTER_RIGHT;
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
        Path chatsDir = ((HeadlessRiderSubapp) getOwnerSubapp()).getChatsDir();
        sessionFile = resolveSessionFile(chatsDir, frameUuid);
        boolean resume = false;

        if (sessionFile != null && Files.exists(sessionFile)) {
            // Existing session — check if messages were sent
            try {
                storedLines = Files.readAllLines(sessionFile, StandardCharsets.UTF_8);
                resume = storedLines.size() > 1; // more than just the header
                // Restore systemPrompt and initialPrompt from header if not already set
                if (!storedLines.isEmpty()) {
                    JsonNode header = mapper.readTree(storedLines.get(0));
                    if (systemPrompt == null) {
                        systemPrompt = header.path("systemPrompt").asText(null);
                    }
                    if (initialPrompt == null) {
                        initialPrompt = header.path("initialPrompt").asText(null);
                    }
                    String headerModel = header.path("model").asText(null);
                    if (headerModel != null) {
                        model = headerModel;
                    }
                    String headerPm = header.path("permissionMode").asText(null);
                    if (headerPm != null) {
                        permissionMode = headerPm;
                    }
                    debug = header.path("debug").asBoolean(debug);
                    appendSystemPrompt = header.path("appendSystemPrompt").asBoolean(appendSystemPrompt);
                }
            } catch (IOException e) {
                log.error("Failed to read session file: {}", sessionFile, e);
                storedLines = null;
            }
        } else {
            // New session — create the file with header
            sessionFile = createSessionFile(chatsDir, frameUuid);
            isNewSession = true;
        }

        session = new ClaudeCodeSession(wd, frameUuid, resume, sessionFile);
        session.setAppendSystemPrompt(appendSystemPrompt);
        session.setEnvOverride(((HeadlessRiderSubapp) getOwnerSubapp()).claudeEnvOverride());

        // MCP config — same name as session file but with _mcp suffix
        mcpConfigFile = mcpConfigPathFromSession(sessionFile);
        mcpConfig = SessionMcpConfig.load(mcpConfigFile);

        // Seed from project default on first-time creation (empty config + non-null seed list)
        if (defaultMcpDirsToSeed != null && !defaultMcpDirsToSeed.isEmpty() && mcpConfig.getDirs().isEmpty()) {
            mcpConfig.getDirs().addAll(defaultMcpDirsToSeed);
            mcpConfig.save(mcpConfigFile);
        }

        // Ensure working directory is always in the dirs list
        String wdStr = wd.toString();
        if (!mcpConfig.getDirs().contains(wdStr)) {
            mcpConfig.getDirs().add(0, wdStr);
            mcpConfig.save(mcpConfigFile);
        }

        // Create MCP context for this session
        HeadlessRiderSubapp hrSubapp = (HeadlessRiderSubapp) getOwnerSubapp();
        hrSubapp.createSessionContext(frameUuid, wdStr, mcpConfig.getDirs());

        // Write CLI MCP config file
        mcpCliConfigFile = writeMcpCliConfig(sessionFile, hrSubapp.getMcpPort(), frameUuid);

        // Toolbar
        Composite toolbar = new Composite(this, SWT.BORDER);
        toolbar.setLayout(new GridLayout(4, false));
        toolbar.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        Label nameLabel = new Label(toolbar, SWT.NONE);
        nameLabel.setText("#" + displayNumber + " " + (chatName != null ? chatName : "Chat"));

        Label wdLabel = new Label(toolbar, SWT.NONE);
        wdLabel.setText(wd.toString());
        wdLabel.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        Combo modelCombo = new Combo(toolbar, SWT.DROP_DOWN | SWT.READ_ONLY);
        for (String m : MODELS) modelCombo.add(m);
        int modelIdx = java.util.Arrays.asList(MODELS).indexOf(model);
        if (modelIdx >= 0) modelCombo.select(modelIdx);
        else { modelCombo.add(model); modelCombo.select(modelCombo.getItemCount() - 1); }
        modelCombo.addListener(SWT.Selection, e -> {
            model = modelCombo.getText();
            updateHeaderModel(model);
        });

        Combo permissionModeCombo = new Combo(toolbar, SWT.DROP_DOWN | SWT.READ_ONLY);
        for (String pm : PERMISSION_MODES) permissionModeCombo.add(pm);
        int pmIdx = java.util.Arrays.asList(PERMISSION_MODES).indexOf(permissionMode);
        if (pmIdx >= 0) permissionModeCombo.select(pmIdx);
        else { permissionModeCombo.add(permissionMode); permissionModeCombo.select(permissionModeCombo.getItemCount() - 1); }
        permissionModeCombo.addListener(SWT.Selection, e -> {
            permissionMode = permissionModeCombo.getText();
        });

        Button debugCheck = new Button(toolbar, SWT.CHECK);
        debugCheck.setText("debug");
        debugCheck.setSelection(debug);
        debugCheck.addListener(SWT.Selection, e -> {
            debug = debugCheck.getSelection();
        });

        // Main sash: tabs on top, input on bottom
        sashForm = new DS_SashForm(this, SWT.VERTICAL);
        sashForm.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        // Tab folder
        CTabFolder tabFolder = new CTabFolder(sashForm, SWT.TOP);
        tabFolder.setSimple(true);

        // Messages tab
        CTabItem messagesTab = new CTabItem(tabFolder, SWT.NONE);
        messagesTab.setText("Messages");
        messagesWebView = new DS_WebView2(tabFolder, SWT.NONE, null, getApp().getWorkingDirectory().resolve("data_runtime/webview2_userdata"));
        messagesTab.setControl(messagesWebView);
        messagesWebView.onReady(() -> {
            if (!isDisposed() && !messagesWebView.isDisposed()) {
                getDisplay().asyncExec(() -> {
                    messagesWebView.navigateToString(buildMessagesHtml());
                    messagesReady = true;
                    replayStoredMessages();
                    // Flush messages that arrived before the webview was ready
                    if (pendingMessages != null) {
                        for (Runnable r : pendingMessages) r.run();
                        pendingMessages = null;
                    }
                    // Auto-send initial prompt for new sessions
                    if (isNewSession && initialPrompt != null && !initialPrompt.isEmpty()) {
                        appendUserMessage(initialPrompt, nowDateTime());
                        appendSessionLine("{\"role\":\"user\",\"text\":" + toJs(initialPrompt) + "}");
                        sendPrompt(initialPrompt);
                    }
                });
            }
        });

        // Raw tab
        CTabItem rawTab = new CTabItem(tabFolder, SWT.NONE);
        rawTab.setText("Raw");
        rawWebView = new DS_WebView2(tabFolder, SWT.NONE, null, getApp().getWorkingDirectory().resolve("data_runtime/webview2_userdata"));
        rawTab.setControl(rawWebView);
        rawWebView.onReady(() -> {
            if (!isDisposed() && !rawWebView.isDisposed()) {
                getDisplay().asyncExec(() -> {
                    rawWebView.navigateToString(buildRawHtml());
                    rawReady = true;
                    replayStoredRawLines();
                });
            }
        });

        // Properties tab
        CTabItem propsTab = new CTabItem(tabFolder, SWT.NONE);
        propsTab.setText("Properties");
        Composite propsComposite = new Composite(tabFolder, SWT.NONE);
        propsTab.setControl(propsComposite);
        GridLayout propsLayout = new GridLayout(2, false);
        propsLayout.marginWidth = 8;
        propsLayout.marginHeight = 8;
        propsComposite.setLayout(propsLayout);

        Label dataDirLabel = new Label(propsComposite, SWT.NONE);
        dataDirLabel.setText("Claude Code data dir: "
                + ((HeadlessRiderSubapp) getOwnerSubapp()).claudeDataDirLabel());
        GridData dataDirLabelData = new GridData(SWT.LEFT, SWT.TOP, false, false);
        dataDirLabelData.horizontalSpan = 2;
        dataDirLabel.setLayoutData(dataDirLabelData);

        Label dirsLabel = new Label(propsComposite, SWT.NONE);
        dirsLabel.setText("MCP Directories:");
        GridData dirsLabelData = new GridData(SWT.LEFT, SWT.TOP, false, false);
        dirsLabelData.horizontalSpan = 2;
        dirsLabel.setLayoutData(dirsLabelData);

        dirList = new org.eclipse.swt.widgets.List(propsComposite, SWT.BORDER | SWT.V_SCROLL | SWT.MULTI);
        dirList.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        Composite dirButtons = new Composite(propsComposite, SWT.NONE);
        dirButtons.setLayout(new GridLayout(1, true));
        dirButtons.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, false, false));

        Button addDirButton = new Button(dirButtons, SWT.PUSH);
        addDirButton.setText("Add...");
        addDirButton.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        addDirButton.addListener(SWT.Selection, e -> {
            DirectoryDialog dd = new DirectoryDialog(getShell());
            dd.setMessage("Select directory for MCP access");
            String selected = dd.open();
            if (selected != null) {
                addMcpDir(selected);
            }
        });

        Button removeDirButton = new Button(dirButtons, SWT.PUSH);
        removeDirButton.setText("Remove");
        removeDirButton.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        removeDirButton.addListener(SWT.Selection, e -> {
            int[] selection = dirList.getSelectionIndices();
            if (selection.length > 0) {
                // Don't allow removing the working directory (index 0)
                for (int i = selection.length - 1; i >= 0; i--) {
                    if (selection[i] > 0) {
                        dirList.remove(selection[i]);
                    }
                }
                saveMcpDirs();
                recreateSessionContext();
            }
        });

        tabFolder.setSelection(0);

        // Populate dir list from loaded config
        populateDirList();

        // Input area
        inputArea = new ChatInputAreaWithAttachments(sashForm, SWT.NONE, getApp());
        inputArea.setSendListener(this::sendMessage);

        // Register as snippet target when input gains focus
        inputArea.getInputText().addListener(SWT.FocusIn,
                e -> SnippetsFrame.registerSnippetTarget(this));

        inputArea.setBlurbButtonListener(e -> showBlurbs());

        // Regular pickup of the draft while the input is focused; history button browses backups.
        inputBackup = new InputBackupStore(getApp(), InputBackupStore.Kind.HR, displayNumber);
        inputBackup.attach(inputArea);
        inputArea.setHistoryButtonListener(e -> InputBackupDialog.openAndApply(getShell(), getApp(), inputArea));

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
            finalizeAssistantStream();
            stopThinking();
            setStatus("Cancelled");
        });

        log.info("Created HeadlessRiderFrame '{}'", getTitle());
    }

    private void sendMessage() {
        String text = inputArea.getText();
        List<Path> files = inputArea.getAttachedFiles();
        if ((text == null || text.trim().isEmpty()) && files.isEmpty()) return;
        // Persist the typed text first, before the input is cleared, so a send is never lost.
        inputBackup.save(text);
        inputArea.clearAndFocus();

        // Build combined prompt: files first, then typed text
        StringBuilder prompt = new StringBuilder();
        for (Path file : files) {
            try {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                String fileName = file.getFileName().toString();
                String label = "Add file: " + fileName;
                appendUserMessage(content, label, true, nowDateTime());
                appendSessionLine("{\"role\":\"user\",\"text\":" + toJs(content)
                        + ",\"msgType\":\"file\",\"label\":" + toJs(label) + "}");
                if (!prompt.isEmpty()) prompt.append("\n\n");
                prompt.append("File: ").append(fileName).append("\n\n").append(content);
            } catch (IOException e) {
                log.error("Failed to read file: {}", file, e);
                appendError("Failed to read file: " + file.getFileName());
            }
        }
        if (text != null && !text.trim().isEmpty()) {
            appendUserMessage(text, nowDateTime());
            appendSessionLine("{\"role\":\"user\",\"text\":" + toJs(text) + "}");
            if (!prompt.isEmpty()) prompt.append("\n\n");
            prompt.append(text);
        }
        if (prompt.isEmpty()) return;
        sendPrompt(prompt.toString());
    }

    /**
     * Called from outside (e.g. Word add-in via AddinHttpsServer) to send a message
     * into this session. Must be called on the SWT thread.
     */
    public void setInputText(String text) {
        if (inputArea != null) {
            inputArea.setText(text);
        }
    }

    @Override
    public boolean acceptsSnippets() {
        return true;
    }

    @Override
    public void insertSnippet(String text) {
        if (inputArea == null || inputArea.isDisposed()) {
            return;
        }
        inputArea.insertAtCaret(text);
    }

    private void showBlurbs() {
        String selectedText = inputArea.getInputText().getSelectionText();
        if (selectedText != null && !selectedText.isEmpty()) {
            BlurbStore store = new BlurbStore(getApp(), BLURBS_FILE);
            List<Blurb> blurbs = new ArrayList<>(store.load());
            blurbs.add(new Blurb(selectedText));
            store.save(blurbs);
            log.info("Auto-added blurb from selection ({} chars)", selectedText.length());
        }

        org.eclipse.swt.graphics.Point buttonLoc = inputArea.getBlurbButton().toDisplay(0, 0);
        BlurbDialog dialog = new BlurbDialog(sashForm.getShell(), buttonLoc, getApp(), BLURBS_FILE);
        String content = dialog.open();
        if (content != null) {
            inputArea.insertAtCaret(content);
        }
    }

    @Override
    public void onFrameStateChanged(FrameStateTransition t) {
        if (t.becameHidden() && SnippetsFrame.getSnippetTarget() == this) {
            SnippetsFrame.registerSnippetTarget(null);
        }
    }

    public void sendExternalMessage(String text) {
        sendExternalMessage(text, null, null);
    }

    public void sendExternalMessage(String text, String msgType, String label) {
        if (msgType != null && label != null) {
            appendUserMessage(text, label, true, nowDateTime());
            appendSessionLine("{\"role\":\"user\",\"text\":" + toJs(text)
                    + ",\"msgType\":" + toJs(msgType) + ",\"label\":" + toJs(label) + "}");
        } else {
            appendUserMessage(text, nowDateTime());
            appendSessionLine("{\"role\":\"user\",\"text\":" + toJs(text) + "}");
        }
        sendPrompt(text);
    }

    private void sendPrompt(String prompt) {
        startThinking();

        appendRawLine("{\"type\":\"input\",\"prompt\":" + toJs(prompt) + "}", true);
        startAssistantStream();

        renderedToolUseIds.clear();

        String mcpPath = mcpCliConfigFile != null ? mcpCliConfigFile.toString() : null;
        session.send(prompt, model, permissionMode, debug, mcpPath != null, mcpPath, systemPrompt, true, new ClaudeCodeSession.Callbacks() {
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
            public void onToolUse(String toolName, JsonNode input, String toolUseId) {
                getDisplay().asyncExec(() -> {
                    if (renderedToolUseIds.add(toolUseId)) {
                        appendToolUse(toolName, input.toString(), toolUseId, nowDateTime());
                    }
                });
            }

            @Override
            public void onToolResult(JsonNode message) {
                getDisplay().asyncExec(() -> renderToolResult(message, nowDateTime()));
            }

            @Override
            public void onSessionId(String sid) {
            }

            @Override
            public void onTaskStarted(String taskId, String description, String toolUseId) {
                getDisplay().asyncExec(() -> appendTaskStatus("Agent started: " + description));
            }

            @Override
            public void onTaskProgress(String taskId, String description, String lastToolName) {
                getDisplay().asyncExec(() -> appendTaskStatus("  " + description + " (" + lastToolName + ")"));
            }

            @Override
            public void onTaskCompleted(String taskId, String summary) {
                getDisplay().asyncExec(() -> appendTaskStatus("Agent completed: " + summary));
            }

            @Override
            public void onResult(JsonNode result) {
                getDisplay().asyncExec(() -> {
                    stopThinking();
                    updateTokenStats(result);
                });
            }

            @Override
            public void onDone() {
                getDisplay().asyncExec(() -> {
                    finalizeAssistantStream();
                    stopThinking();
                });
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
    // =========================================================================
    // Font management
    // =========================================================================

    private String buildMessagesFontCss() {
        FontDataCfg fc = getApp().getDefaultEditorFontDataCfg();
        return "font-family: '" + fc.getName() + "', sans-serif; font-size: " + fc.getHeight() + "pt;";
    }

    private String buildRawFontCss() {
        FontDataCfg fc = getApp().getDefaultMonospacedFontDataCfg();
        return "font-family: '" + fc.getName() + "', monospace; font-size: " + fc.getHeight() + "pt;";
    }

    private String buildMessagesCodeFontCss() {
        FontDataCfg fc = getApp().getDefaultMonospacedFontDataCfg();
        return "font-family: '" + fc.getName() + "', monospace;";
    }

    private String buildMessagesHtml() {
        return buildMessagesHtml(getApp());
    }

    /**
     * Build the messages-view HTML with the app's editor/monospace fonts applied.
     * Package-private static so the sibling {@link ClaudeCodeUiFrame} transcript tab can
     * reuse the exact same rendering surface (HTML + JS API) without duplicating the template.
     */
    static String buildMessagesHtml(App app) {
        FontDataCfg ef = app.getDefaultEditorFontDataCfg();
        FontDataCfg mf = app.getDefaultMonospacedFontDataCfg();
        String fontCss = "font-family: '" + ef.getName() + "', sans-serif; font-size: " + ef.getHeight() + "pt;";
        String codeCss = "font-family: '" + mf.getName() + "', monospace;";
        return MESSAGES_HTML_TEMPLATE
                .replace(MESSAGES_FONT_PLACEHOLDER, fontCss)
                .replace(MESSAGES_CODE_FONT_PLACEHOLDER, codeCss);
    }

    private String buildRawHtml() {
        return RAW_HTML_TEMPLATE.replace(RAW_FONT_PLACEHOLDER, buildRawFontCss());
    }

    private void applyFontViaJs(DS_WebView2 webView, FontDataCfg fc, String fallback) {
        String js = "document.body.style.fontFamily=\"'" + fc.getName() + "', " + fallback + "\";"
                + "document.body.style.fontSize='" + fc.getHeight() + "pt';";
        webView.executeScript(js, null);
    }

    private void applyMessagesCodeFontViaJs(DS_WebView2 webView, FontDataCfg fc) {
        String js = "var s=document.getElementById('codeFontStyle');"
                + "if(s){s.textContent=\".content code{font-family:'" + fc.getName() + "',monospace;}\";}";
        webView.executeScript(js, null);
    }

    @Override
    public void onAppConfigChanged() {
        if (messagesReady && messagesWebView != null && !messagesWebView.isDisposed()) {
            applyFontViaJs(messagesWebView, getApp().getDefaultEditorFontDataCfg(), "sans-serif");
            applyMessagesCodeFontViaJs(messagesWebView, getApp().getDefaultMonospacedFontDataCfg());
        }
        if (rawReady && rawWebView != null && !rawWebView.isDisposed()) {
            applyFontViaJs(rawWebView, getApp().getDefaultMonospacedFontDataCfg(), "monospace");
        }
    }

    // =========================================================================
    // WebView2 message rendering
    // =========================================================================

    private void execMessages(String script) {
        if (messagesWebView.isDisposed()) return;
        if (!messagesReady) {
            if (pendingMessages != null) {
                String captured = script;
                pendingMessages.add(() -> messagesWebView.executeScript(captured, null));
            }
            return;
        }
        messagesWebView.executeScript(script, null);
    }

    /** Local wall-clock date+time label for messages rendered live (replayed history passes null). */
    private static final java.time.format.DateTimeFormatter MSG_DATETIME_FORMAT =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static String nowDateTime() {
        return LocalDateTime.now().format(MSG_DATETIME_FORMAT);
    }

    private void appendUserMessage(String text, String ts) {
        execMessages("addMsg('You:', 'role-user', " + toJs(text) + ", false, " + toJs(ts) + ")");
    }

    private void appendUserMessage(String text, String label, boolean collapsed, String ts) {
        execMessages("addMsg(" + toJs(label) + ", 'role-user', " + toJs(text)
                + ", " + collapsed + ", " + toJs(ts) + ")");
    }

    private void startAssistantStream() {
        execMessages("startStream(" + toJs(nowDateTime()) + ")");
        streamActive = true;
        streamBuffer = new StringBuilder();
    }

    private void appendStreamDelta(String text) {
        if (!streamActive) {
            startAssistantStream();
        }
        streamBuffer.append(text);
        execMessages("appendDelta(" + toJs(text) + ")");
    }

    private void finalizeAssistantStream() {
        if (streamBuffer != null && !streamBuffer.isEmpty()) {
            String html = renderMarkdown(streamBuffer.toString());
            execMessages("endStreamHtml(" + toJs(html) + ")");
        } else {
            execMessages("endStream()");
        }
        streamActive = false;
        streamBuffer = null;
    }

    private void appendCostSummary(String summary) {
        execMessages("addCost(" + toJs(summary) + ")");
    }

    private void appendError(String error) {
        execMessages("addMsg('Error:', 'role-error', " + toJs(error) + ", false, " + toJs(nowDateTime()) + ")");
    }

    private void appendToolUse(String toolName, String inputJson, String toolUseId, String meta) {
        execMessages("addToolUse(" + toJs(toolName) + "," + toJs(inputJson) + ","
                + toJs(toolUseId) + "," + toJs(meta) + ")");
    }

    private void appendToolResult(String toolUseId, String resultText, boolean isError, String meta) {
        execMessages("addToolResult(" + toJs(toolUseId) + "," + toJs(resultText) + ","
                + isError + "," + toJs(meta) + ")");
    }

    private void appendTaskStatus(String text) {
        execMessages("addTaskStatus(" + toJs(text) + ")");
    }

    private void renderToolResult(JsonNode message, String meta) {
        JsonNode content = message.path("message").path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                if ("tool_result".equals(block.path("type").asText())) {
                    String toolUseId = block.path("tool_use_id").asText("");
                    boolean isError = block.path("is_error").asBoolean(false);
                    // Content can be a string or an array of text blocks
                    JsonNode contentNode = block.path("content");
                    String text;
                    if (contentNode.isArray()) {
                        StringBuilder sb = new StringBuilder();
                        for (JsonNode item : contentNode) {
                            if ("text".equals(item.path("type").asText())) {
                                if (!sb.isEmpty()) sb.append("\n");
                                sb.append(item.path("text").asText(""));
                            }
                        }
                        text = sb.toString();
                    } else {
                        text = contentNode.asText("");
                    }
                    appendToolResult(toolUseId, text, isError, meta);
                }
            }
        }
        // Also check the convenience field
        JsonNode toolUseResult = message.path("tool_use_result");
        if (toolUseResult.isTextual()) {
            // Already handled via content blocks above
        }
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
        String fileUuid = uuid.replace('-', '_');
        try (var stream = Files.list(chatsDir)) {
            return stream
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.endsWith("_" + fileUuid + ".json")
                                || name.endsWith("_" + uuid + ".json"); // backwards compat
                    })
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
            String fileUuid = uuid.replace('-', '_');
            Path file = chatsDir.resolve(timestamp + "_" + fileUuid + ".json");
            var headerNode = mapper.createObjectNode()
                    .put("sessionId", uuid)
                    .put("chatName", chatName)
                    .put("workingDirectory", workingDirectory)
                    .put("createdAt", LocalDateTime.now().format(Globals.TIMESTAMP_FORMAT));
            if (systemPrompt != null) {
                headerNode.put("systemPrompt", systemPrompt);
            }
            if (initialPrompt != null) {
                headerNode.put("initialPrompt", initialPrompt);
            }
            if (model != null) {
                headerNode.put("model", model);
            }
            if (permissionMode != null) {
                headerNode.put("permissionMode", permissionMode);
            }
            headerNode.put("debug", debug);
            headerNode.put("appendSystemPrompt", appendSystemPrompt);
            String header = mapper.writeValueAsString(headerNode);
            Files.writeString(file, header + "\n", StandardCharsets.UTF_8);
            log.info("Created session file: {}", file);
            return file;
        } catch (Exception e) {
            log.error("Failed to create session file", e);
            return null;
        }
    }

    /**
     * Rewrite the session-file header's {@code model} field in place, preserving line 0's
     * other fields and all NDJSON message lines. Keeps the toolbar combo choice across
     * frame reopen (the header is otherwise written only at creation).
     */
    private void updateHeaderModel(String model) {
        if (sessionFile == null) return;
        try {
            List<String> lines = Files.readAllLines(sessionFile, StandardCharsets.UTF_8);
            if (lines.isEmpty()) return;
            ObjectNode header = (ObjectNode) mapper.readTree(lines.get(0));
            header.put("model", model);
            StringBuilder sb = new StringBuilder(mapper.writeValueAsString(header)).append('\n');
            for (int i = 1; i < lines.size(); i++) {
                sb.append(lines.get(i)).append('\n');
            }
            Files.writeString(sessionFile, sb.toString(), StandardCharsets.UTF_8);
            log.info("HR #{}: updated model in header -> {}", displayNumber, model);
        } catch (Exception e) {
            log.error("Failed to update model in header: {}", sessionFile, e);
        }
    }

    // =========================================================================
    // Replay stored messages
    // =========================================================================

    private void replayStoredMessages() {
        if (storedLines == null || storedLines.size() <= 1) return;

        Set<String> replayedToolUseIds = new HashSet<>();

        for (int i = 1; i < storedLines.size(); i++) {
            String line = storedLines.get(i);
            if (line.isBlank()) continue;

            try {
                JsonNode node = mapper.readTree(line);

                // User prompt (synthetic line with "role" and "text")
                if (node.has("role") && "user".equals(node.path("role").asText())
                        && node.has("text")) {
                    String msgType = node.path("msgType").asText(null);
                    String label = node.path("label").asText(null);
                    if (msgType != null && label != null) {
                        appendUserMessage(node.path("text").asText(""), label, true, null);
                    } else {
                        appendUserMessage(node.path("text").asText(""), null);
                    }
                    continue;
                }

                String type = node.path("type").asText("");
                switch (type) {
                    case "assistant" -> {
                        JsonNode content = node.path("message").path("content");
                        if (content.isArray()) {
                            StringBuilder textSb = new StringBuilder();
                            for (JsonNode block : content) {
                                String blockType = block.path("type").asText("");
                                if ("text".equals(blockType)) {
                                    if (!textSb.isEmpty()) textSb.append("\n");
                                    textSb.append(block.path("text").asText(""));
                                } else if ("tool_use".equals(blockType)) {
                                    String toolUseId = block.path("id").asText("");
                                    if (replayedToolUseIds.add(toolUseId)) {
                                        // Flush any accumulated text before the tool block
                                        if (!textSb.isEmpty()) {
                                            appendAssistantHtml(renderMarkdown(textSb.toString()));
                                            textSb.setLength(0);
                                        }
                                        appendToolUse(
                                                block.path("name").asText(""),
                                                block.path("input").toString(),
                                                toolUseId, null);
                                    }
                                }
                            }
                            // Flush remaining text
                            if (!textSb.isEmpty()) {
                                appendAssistantHtml(renderMarkdown(textSb.toString()));
                            }
                        }
                    }
                    case "user" -> {
                        // Tool result — only top-level
                        String parentToolUseId = node.path("parent_tool_use_id").asText(null);
                        if (parentToolUseId == null || node.path("parent_tool_use_id").isNull()) {
                            renderToolResult(node, null);
                        }
                    }
                    case "system" -> {
                        String subtype = node.path("subtype").asText("");
                        switch (subtype) {
                            case "task_started" -> appendTaskStatus(
                                    "Agent started: " + node.path("description").asText(""));
                            case "task_progress" -> appendTaskStatus(
                                    "  " + node.path("description").asText("") +
                                    " (" + node.path("last_tool_name").asText("") + ")");
                            case "task_notification" -> appendTaskStatus(
                                    "Agent completed: " + node.path("summary").asText(""));
                        }
                    }
                    case "result" -> {
                        updateTokenStats(node);
                    }
                    // stream_event — skip (text was captured in assistant message)
                }
            } catch (Exception e) {
                log.warn("Failed to parse stored line for replay: {}", line, e);
            }
        }

        messagesWebView.executeScript("window.scrollTo(0, document.body.scrollHeight)", null);
        freeStoredLinesIfDone();
        logSessionTokenCount();
    }

    /**
     * Sanity-check the chat's reported "ctx" reading after a session load by
     * asking Anthropic's count_tokens what the conversation content actually
     * contains. Runs on a background thread; log-only, no UI side-effects.
     * Difference vs. the chat's later "ctx" reading reveals CC's hidden prefix
     * (system prompt + tool catalog).
     */
    private void logSessionTokenCount() {
        if (sessionFile == null) return;
        Path captured = sessionFile;
        Thread t = new Thread(() -> {
            try {
                String apiKey = com.sodol.dscw.cli_util_apps.SessionTokenCounter.loadApiKey();
                if (apiKey == null) {
                    log.info("Session token count: skipped (no ~/.japp/.claude_api_key)");
                    return;
                }
                var r = com.sodol.dscw.cli_util_apps.SessionTokenCounter.count(captured, apiKey, null);
                if (!r.isSuccess()) {
                    log.warn("Session token count failed: {}", r.error());
                    return;
                }
                log.info("Session token count [{}]: total={} sys={} user={} assistant={} msgs={}",
                        r.chatName(), r.totalTokens(), r.systemPromptTokens(),
                        r.userTokens(), r.assistantTokens(), r.messageCount());
            } catch (Throwable ex) {
                log.warn("Session token count threw: {}", ex.getMessage(), ex);
            }
        }, "session-token-count");
        t.setDaemon(true);
        t.start();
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


    // =========================================================================
    // MCP config
    // =========================================================================

    private void addMcpDir(String dir) {
        if (mcpConfig.getDirs().contains(dir)) return;
        mcpConfig.getDirs().add(dir);
        mcpConfig.save(mcpConfigFile);
        dirList.add(dir);
        recreateSessionContext();
    }

    private void saveMcpDirs() {
        List<String> dirs = new ArrayList<>();
        for (String item : dirList.getItems()) {
            dirs.add(item);
        }
        mcpConfig.setDirs(dirs);
        mcpConfig.save(mcpConfigFile);
    }

    private void recreateSessionContext() {
        HeadlessRiderSubapp hrSubapp = (HeadlessRiderSubapp) getOwnerSubapp();
        String wdStr = workingDirectory != null ? workingDirectory : getApp().getWorkingDirectory().toString();
        hrSubapp.createSessionContext(frameUuid, wdStr, mcpConfig.getDirs());
    }

    private void populateDirList() {
        if (dirList == null || dirList.isDisposed()) return;
        dirList.removeAll();
        for (String dir : mcpConfig.getDirs()) {
            dirList.add(dir);
        }
    }

    /**
     * Derive MCP config file path from session file path.
     * Session: {timestamp}_{uuid}.json → MCP: {timestamp}_{uuid}_mcp.json
     */
    private Path mcpConfigPathFromSession(Path sessionFilePath) {
        if (sessionFilePath == null) return null;
        String name = sessionFilePath.getFileName().toString();
        String mcpName = name.replaceFirst("\\.json$", "_mcp.json");
        return sessionFilePath.getParent().resolve(mcpName);
    }

    /**
     * Write the MCP CLI config file that gets passed to claude --mcp-config.
     * Points to this session's context on the shared HTTP MCP server.
     * Derived from session file: {timestamp}_{uuid}.json → {timestamp}_{uuid}_cli_mcp.json
     */
    private Path writeMcpCliConfig(Path sessionFilePath, int port, String uuid) {
        if (sessionFilePath == null) return null;
        try {
            String name = sessionFilePath.getFileName().toString();
            String cliName = name.replaceFirst("\\.json$", "_cli_mcp.json");
            Path file = sessionFilePath.getParent().resolve(cliName);
            String url = "http://localhost:" + port + "/" + uuid + "/mcp";
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(
                    mapper.createObjectNode().set("mcpServers",
                            mapper.createObjectNode().set("hr-mcp",
                                    mapper.createObjectNode().put("type", "http").put("url", url))));
            Files.writeString(file, json, StandardCharsets.UTF_8);
            log.debug("Wrote CLI MCP config: {}", file);
            return file;
        } catch (Exception e) {
            log.error("Failed to write CLI MCP config", e);
            return null;
        }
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
        if (inputBackup != null) inputBackup.stop();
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
    static String toJs(String s) {
        try {
            return mapper.writeValueAsString(s);
        } catch (JsonProcessingException e) {
            log.error("Failed to encode string for JS", e);
            return "\"\"";
        }
    }

    private void updateTokenStats(JsonNode result) {
        long durationMs = result.path("duration_ms").asLong(0);
        int turns = result.path("num_turns").asInt(0);

        // Per-turn token stats. The top-level usage block sums across all
        // iterations of a single CC invocation � so cache_read_input_tokens
        // there is N x the real prompt size when N tool turns happened.
        // The per-iteration usage entries each carry the real prompt size, so
        // we read the latest iteration to get the actual context-window usage.
        // Output tokens are still summed at top-level (correct for "produced
        // this call").
        JsonNode usage = result.path("usage");
        JsonNode iterations = usage.path("iterations");
        JsonNode lastIter = (iterations.isArray() && !iterations.isEmpty())
                ? iterations.get(iterations.size() - 1)
                : usage;

        long inputTokens = lastIter.path("input_tokens").asLong(0);
        long cacheCreation = lastIter.path("cache_creation_input_tokens").asLong(0);
        long cacheRead = lastIter.path("cache_read_input_tokens").asLong(0);
        long outputTokens = usage.path("output_tokens").asLong(0);
        long turnContext = inputTokens + cacheCreation + cacheRead;


        // Context window from modelUsage
        JsonNode modelUsage = result.path("modelUsage");
        if (modelUsage.isObject()) {
            var fields = modelUsage.fields();
            if (fields.hasNext()) {
                JsonNode mu = fields.next().getValue();
                long cw = mu.path("contextWindow").asLong(0);
                if (cw > 0) contextWindow = cw;
            }
        }

        // Update cumulative
        totalContextTokens = turnContext;
        totalOutputTokens += outputTokens;

        // Format cost summary for chat
        String pct = contextWindow > 0
                ? String.format("%.1f%%", turnContext * 100.0 / contextWindow) : "?%";
        String summary = String.format("%.1fs | %d turn%s | %s out | %s ctx (%s)",
                durationMs / 1000.0, turns, turns == 1 ? "" : "s",
                fmtTokens(outputTokens), fmtTokens(turnContext), pct);
        appendCostSummary(summary);

        // Format status bar
        String ctxLabel = contextWindow > 0
                ? String.format("%s / %s (%s)", fmtTokens(turnContext), fmtTokens(contextWindow), pct)
                : fmtTokens(turnContext);
        setStatus(String.format("Ready | %s", ctxLabel));
    }

    private static String fmtTokens(long tokens) {
        if (tokens >= 1_000_000) return String.format("%.1fM", tokens / 1_000_000.0);
        if (tokens >= 1_000) return String.format("%.1fK", tokens / 1_000.0);
        return String.valueOf(tokens);
    }

    static String renderMarkdown(String markdown) {
        var document = mdParser.parse(markdown);
        return mdRenderer.render(document);
    }

    private void appendAssistantHtml(String html) {
        execMessages("addMsgHtml('Claude:', 'role-assistant', " + toJs(html) + ")");
    }

    private void appendSessionLine(String line) {
        if (session != null) {
            session.appendToSessionFile(line);
        }
    }
}
