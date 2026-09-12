package com.sodol.japp.subapps.elog_editor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.core.*;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.headless_rider.elog.Analysis;
import com.sodol.headless_rider.elog.AssistResult;
import com.sodol.headless_rider.elog.CheckReport;
import com.sodol.headless_rider.elog.ElogBackup;
import com.sodol.headless_rider.elog.ElogFile;
import com.sodol.japp.subapps.default_subapp.snippets.SnippetsFrame;
import com.sodol.japp.ui.ToolbarButton;
import com.sodol.japp.webview2.DS_WebView2;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.CTabItem;
import org.eclipse.swt.custom.SashForm;
import org.eclipse.swt.dnd.Clipboard;
import org.eclipse.swt.dnd.TextTransfer;
import org.eclipse.swt.dnd.Transfer;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.graphics.GC;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.layout.RowData;
import org.eclipse.swt.widgets.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.List;
import java.util.function.Consumer;

/**
 * Elog source editor hosted in WebView2 with CodeMirror. The document of record is the
 * {@link #content} string in this class: the browser posts the full text after every change,
 * so saving, dirty checks, guided reading and the MCP tools never wait on the browser.
 * Line separators in {@link #content} are always LF; the file delimiter is restored on save.
 */
public class ElogEditorFrame extends ContentFrame implements DS_SingleRowCfg, EditableFrame {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String VIRTUAL_BASE = "https://virtual.local/elog_editor/";
    private static final Map<String, String> MIME_TYPES = Map.of(
            ".html", "text/html", ".js", "application/javascript", ".css", "text/css",
            ".json", "application/json", ".png", "image/png", ".svg", "image/svg+xml");
    private static int untitledCounter;
    private static final int BACKUP_INTERVAL_MS = 30_000;

    /** Editing commands. Java-side ones have no script name and are handled in {@link #perform}. */
    enum Action {
        UNDO("Undo\tCtrl+Z", "undo", true), REDO("Redo\tCtrl+Shift+Z", "redo", true),
        CUT("Cut\tCtrl+X", null, true), COPY("Copy\tCtrl+C", null, false),
        PASTE("Paste\tCtrl+V", null, true), SELECT_ALL("Select all\tCtrl+A", "selectAll", false),
        DUPLICATE("Duplicate line or selection\tCtrl+D", "duplicate", true),
        DELETE_LINE("Delete line\tCtrl+Y", "deleteLine", true),
        MOVE_UP("Move line up\tAlt+Shift+Up", "moveUp", true),
        MOVE_DOWN("Move line down\tAlt+Shift+Down", "moveDown", true),
        INDENT("Indent\tTab", "indent", true), UNINDENT("Unindent\tShift+Tab", "unindent", true),
        LINE_COMMENT("Toggle line comment\tCtrl+/", "lineComment", true),
        BLOCK_COMMENT("Toggle block comment\tCtrl+Shift+/", "blockComment", true),
        JOIN_LINES("Join lines\tCtrl+Shift+J", "joinLines", true),
        NEW_LINE("New line below\tShift+Enter", "newLine", true),
        NEW_LINE_BEFORE("New line above\tCtrl+Alt+Enter", "newLineBefore", true),
        EXTEND("Extend selection\tCtrl+W", "extend", false),
        SHRINK("Shrink selection\tCtrl+Shift+W", "shrink", false),
        FIND("Find\tCtrl+F", null, false), REPLACE("Replace\tCtrl+R", null, true),
        COMPLETE("Complete code\tCtrl+Space", null, true),
        DEFINITION("Go to definition\tCtrl+B", null, false),
        INFORMATION("Quick information\tCtrl+Q", null, false),
        USAGES("Find usages\tAlt+F7", null, false),
        PROJECTS("Elog projects", null, false),
        GO_LINE("Go to line\tCtrl+G", null, false),
        MATCH_BRACKET("Matching bracket\tCtrl+Shift+M", "matchBracket", false),
        PREVIOUS_TAB("Previous editor tab\tAlt+Left", null, false),
        NEXT_TAB("Next editor tab\tAlt+Right", null, false),
        SAVE("Save all Elog documents\tCtrl+S", null, false),
        RELOAD("Reload file", null, false), CLOSE("Close tab\tCtrl+F4", null, false);

        final String label;
        final String script;
        final boolean requiresEditing;

        Action(String label, String script, boolean requiresEditing) {
            this.label = label;
            this.script = script;
            this.requiresEditing = requiresEditing;
        }
    }

    record FindResult(boolean found, boolean wrapped) {}

    @DS_ORM protected Path filePath;
    @DS_ORM protected int caretOffset;
    @DS_ORM protected int topLine;
    @DS_ORM private boolean mcpMode;
    @DS_ORM private String collaborationSessionId;
    @DS_ORM private boolean sourceVisible;
    @DS_ORM private int sashWeightEditor = 60;
    @DS_ORM private int sashWeightSource = 40;
    /** Split between the editor and the check pane under it, once the pane has been opened. */
    @DS_ORM private int sashWeightEditorTop = 70;
    @DS_ORM private int sashWeightCheck = 30;
    protected ElogFindBar findBar;
    protected Analysis analysis;
    protected long revision;

    private final int untitledNumber = ++untitledCounter;
    private final Runnable analysisTimer = this::submitAnalysis;
    private final Runnable backupTick = this::onBackupTick;
    private boolean backupTimerScheduled;
    private String lastBackupContent;
    private ElogFile.Contents saved;
    private String content = "";
    private String savedText = "";
    private DS_WebView2 webView;
    private SashForm sashForm;
    private Composite editorPane;
    private ElogSourcePane sourcePane;
    private ToolbarButton refreshSourceButton;
    /** Editor above, check log below; the pane and its WebView2 are created on the first check. */
    private SashForm editorSash;
    private Composite checkPane;
    private SectionedBar3 checkBar;
    private Label checkStatus;
    private ElogCheckReportView checkView;
    private ToolbarButton checkButton;
    private boolean checkVisible;
    private boolean checkRunning;
    private boolean editorReady;
    private boolean editorFocused;
    private boolean canUndo;
    private boolean canRedo;
    private int selectionStart;
    private int selectionEnd;
    private int caretLine;
    private int caretColumn;
    private SectionedBar3 statusBar;
    private Label positionLabel;
    private Label documentLabel;
    private Label syntaxLabel;
    private String syntaxStatus = "";
    private SectionedBar3 toolbar;
    private ToolbarButton saveButton;
    private ToolbarButton reloadButton;
    private ToolbarButton saveAsButton;
    private ToolbarButton replaceButton;
    private ToolbarButton undoButton;
    private ToolbarButton redoButton;
    private Button mcpModeButton;
    private Combo sessionCombo;
    private List<McpSessionProvider.Session> sessions = List.of();
    private int highlightedLine = -1;
    private Path protectedPath;
    private String externalError;
    private boolean dirty;
    private boolean externalChange;
    private String analysisError;
    private Menu contextMenu;
    private MenuItem ligaturesMenuItem;
    private int assistanceRequestId = -1;
    private int assistanceResultId = -1;
    private List<AssistResult.Item> assistanceItems = List.of();
    /** Persisted with the document settings, so a restored tab keeps the project it was opened from. */
    @DS_ORM private String preferredAssistanceProject = "";
    private int pendingSelectionEnd = -1;

    public ElogEditorFrame(ElogEditorSubapp owner, Path path, ElogFile.Contents contents) {
        super(owner);
        filePath = path;
        saved = contents;
        content = normalize(contents.text());
        savedText = content;
        if (path != null) {
            loadCfg(documentSettingsPath());
            filePath = path;
        }
    }

    @Override
    public ElogEditorSubapp getOwnerSubapp() {
        return (ElogEditorSubapp) super.getOwnerSubapp();
    }

    @Override
    public String getTitle() {
        String name = filePath == null ? "Untitled-" + untitledNumber + ".elog" : filePath.getFileName().toString();
        return (dirty ? "*" : "") + name;
    }

    /**
     * The tab shows the bare file name; the absolute path goes on the tab as a tooltip.
     * Done here because ContentFrame.setTabItem() also calls updateTabText(), so a frame
     * dragged to another panel gets a fresh tab item with the tooltip already on it.
     */
    @Override
    protected void updateTabText() {
        super.updateTabText();
        if (tabItem != null) {
            tabItem.setToolTipText(filePath != null ? filePath.toAbsolutePath().toString() : null);
        }
    }

    @Override
    public PanelName getDefaultPanel() { return PanelName.CENTER_LEFT; }

    // =========================================================================
    // Construction
    // =========================================================================

    /**
     * Only the layout and the dispose listener are set up here; the widgets, the WebView2 and the
     * backup are built in {@link #buildContent} on the next event-loop turn. At startup that turn
     * comes after the shell has opened, so restoring pinned editor tabs no longer delays the window.
     * Until then the frame is an empty composite: every method that touches a widget checks for it.
     */
    @Override
    public void createContent() {
        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        layout.verticalSpacing = 0;
        setLayout(layout);
        addListener(SWT.Dispose, this::disposeResources);
        long scheduled = System.nanoTime();
        getDisplay().asyncExec(() -> buildContent(scheduled));
    }

    private void buildContent(long scheduled) {
        if (isDisposed() || toolbar != null) return;
        long started = System.nanoTime();
        createToolbar();
        createMainContent();
        createStatusBar();
        createContextMenu();
        refreshSessions();
        applyMcpMode();
        onAppConfigChanged();
        updateStatus();
        writeBackup();  // snapshot of the document as opened, like TMC
        layout(true, true);
        log.debug("ElogEditor frame built for {} in {} ms, {} ms after scheduling", getTitle(),
                (System.nanoTime() - started) / 1_000_000, (started - scheduled) / 1_000_000);
    }

    private void createMainContent() {
        sashForm = new SashForm(this, SWT.HORIZONTAL);
        sashForm.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        editorPane = new Composite(sashForm, SWT.NONE);
        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        layout.verticalSpacing = 0;
        editorPane.setLayout(layout);
        findBar = new ElogFindBar(this, editorPane);

        editorSash = new SashForm(editorPane, SWT.VERTICAL);
        editorSash.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        Path userDataPath = getApp().getWorkingDirectory().toAbsolutePath().resolve("data_runtime/webview2_elog_editor");
        // Offline: the editor only ever loads its own resources; nothing from this view may reach the network.
        webView = new DS_WebView2(editorSash, SWT.NONE, this::onWebViewReady, userDataPath, true);
        sourcePane = new ElogSourcePane(sashForm, this);
        sourcePane.addListener(SWT.Resize, this::sourcePaneResized);
        sashForm.setWeights(new int[]{sashWeightEditor, sashWeightSource});
        sashForm.setMaximizedControl(sourceVisible ? null : editorPane);
    }

    private void toggleSourceView() {
        if (sourceVisible) {
            rememberSourceWeights();
            sourcePane.hideFindBar();
            sourceVisible = false;
            sashForm.setMaximizedControl(editorPane);
            focusEditor();
        } else {
            sourceVisible = true;
            sashForm.setMaximizedControl(null);
            sashForm.setWeights(new int[]{sashWeightEditor, sashWeightSource});
            refreshSource();
        }
        saveDocumentSettings();
        updateToolbar();
    }

    private void refreshSource() {
        scriptResult("elogGetSource()", this::sourceReceived);
    }

    private void sourceReceived(JsonNode snapshot) {
        sourcePane.showSource(snapshot.path("text").asText(""), snapshot.path("caret").asInt());
    }

    private void sourcePaneResized(Event event) {
        // SashForm updates its weights after resizing its children.
        getDisplay().asyncExec(this::saveSourceLayout);
    }

    private void saveSourceLayout() {
        if (isDisposed()) return;
        if (rememberSourceWeights()) saveDocumentSettings();
    }

    private boolean rememberSourceWeights() {
        if (!sourceVisible || sashForm == null) return false;
        int[] weights = sashForm.getWeights();
        if (weights[0] == sashWeightEditor && weights[1] == sashWeightSource) return false;
        sashWeightEditor = weights[0];
        sashWeightSource = weights[1];
        return true;
    }

    // =========================================================================
    // Document check
    // =========================================================================

    /** Verify this document as typed and show the log in the pane under the editor. */
    private void checkDocument() {
        if (checkRunning || isDisposed()) return;
        showCheckPane();
        checkRunning = true;
        checkButton.setEnabled(false);
        checkStatus.setText("Checking " + getTitle() + "…");
        checkBar.requestLayout();
        getOwnerSubapp().checkDocument(this, this::showCheckReport, this::showCheckError);
    }

    private void showCheckReport(CheckReport report) {
        if (isDisposed()) return;
        checkRunning = false;
        checkButton.setEnabled(true);
        checkStatus.setText(LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "  "
                + report.errors() + " errors, " + report.warnings() + " warnings  (" + report.millis() + " ms, "
                + report.engine() + ")");
        checkBar.requestLayout();
        checkView.show(report);
    }

    private void showCheckError(String error) {
        if (isDisposed()) return;
        checkRunning = false;
        checkButton.setEnabled(true);
        checkStatus.setText(error);
        checkBar.requestLayout();
        checkView.showError(error);
    }

    /** The pane is built on first use: its WebView2 is not worth paying for on every editor open. */
    private void showCheckPane() {
        if (checkPane == null) {
            checkPane = new Composite(editorSash, SWT.NONE);
            GridLayout layout = new GridLayout(1, false);
            layout.marginWidth = 0;
            layout.marginHeight = 0;
            layout.verticalSpacing = 0;
            checkPane.setLayout(layout);
            checkBar = new SectionedBar3(checkPane, getApp().getAppFontDataCfg().toFontData());
            checkBar.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
            checkStatus = checkBar.getSectionLeft().addLabel("");
            checkBar.getSectionRight().addButton("Close", "Hide the check log", this::hideCheckPane);
            checkBar.enableWrapping();
            checkBar.requestLayout();
            checkView = new ElogCheckReportView(checkPane, getApp(), "Checking…", this::openCheckLocation);
            checkView.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
            checkPane.addListener(SWT.Resize, e -> getDisplay().asyncExec(this::saveCheckLayout));
        }
        if (!checkVisible) {
            checkVisible = true;
            editorSash.setMaximizedControl(null);
            editorSash.setWeights(new int[]{sashWeightEditorTop, sashWeightCheck});
            editorSash.layout(true, true);
        }
    }

    private void hideCheckPane() {
        if (!checkVisible) return;
        rememberCheckWeights();
        checkVisible = false;
        editorSash.setMaximizedControl(webView);
        saveDocumentSettings();
        focusEditor();
    }

    private void openCheckLocation(Path file, int line, int column) {
        if (file == null || file.equals(filePath)) {
            goTo(line, column);
            return;
        }
        ElogEditorFrame target = getOwnerSubapp().openFile(file, preferredAssistanceProject);
        if (target != null) target.goTo(line, column);
    }

    private void saveCheckLayout() {
        if (isDisposed()) return;
        if (rememberCheckWeights()) saveDocumentSettings();
    }

    private boolean rememberCheckWeights() {
        if (!checkVisible || editorSash == null || editorSash.getMaximizedControl() != null) return false;
        int[] weights = editorSash.getWeights();
        if (weights.length < 2 || (weights[0] == sashWeightEditorTop && weights[1] == sashWeightCheck)) return false;
        sashWeightEditorTop = weights[0];
        sashWeightCheck = weights[1];
        return true;
    }

    private void createToolbar() {
        toolbar = new SectionedBar3(this, getApp().getAppFontDataCfg().toFontData());
        SectionedBar3.ToolbarSection files = toolbar.getSectionLeft();
        files.addButton("Projects", "Configure Elog projects", getOwnerSubapp()::showProjects);
        files.addButton("Source", "Toggle source view", this::toggleSourceView);
        saveButton = files.addButton("Save", "Save this document", this::saveDocument);
        saveAsButton = files.addButton("Save as...", "Save this document to another file", this::saveAs);
        reloadButton = files.addButton("Reload", "Reload this document from disk", this::reloadFromDisk);

        SectionedBar3.ToolbarSection edits = toolbar.getSectionCenter();
        refreshSourceButton = edits.addButton("Refresh Source", "Pull editor content into source view", this::refreshSource);
        undoButton = edits.addButton("Undo", "Undo (Ctrl+Z)", () -> perform(Action.UNDO));
        redoButton = edits.addButton("Redo", "Redo (Ctrl+Shift+Z)", () -> perform(Action.REDO));
        edits.addButton("Find", "Find (Ctrl+F)", () -> perform(Action.FIND));
        replaceButton = edits.addButton("Replace", "Replace (Ctrl+R)", () -> perform(Action.REPLACE));
        SectionedBar3.ToolbarSection collaboration = toolbar.getSectionRight();
        checkButton = collaboration.addButton("Check", "Verify this document: syntax, keywords and name resolution", this::checkDocument);
        collaboration.addButton("Syntax", "Show syntax details", this::showDetails);
        sessionCombo = new Combo(edits.getComposite(), SWT.DROP_DOWN | SWT.READ_ONLY);
        sessionCombo.setLayoutData(new RowData(220, SWT.DEFAULT));
        sessionCombo.setVisibleItemCount(12);
        sessionCombo.addListener(SWT.Selection, this::sessionChosen);
        sessionCombo.addListener(SWT.FocusIn, this::focusChanged);
        mcpModeButton = new Button(collaboration.getComposite(), SWT.CHECK);
        mcpModeButton.setText("MCP mode");
        mcpModeButton.addListener(SWT.Selection, this::mcpModeChanged);
        mcpModeButton.addListener(SWT.FocusIn, this::focusChanged);
        // All sections exist now, so the fixed-column GridLayout can give way to the wrapping one.
        toolbar.enableWrapping();
        toolbar.requestLayout();
    }

    private void createStatusBar() {
        statusBar = new SectionedBar3(this, getApp().getAppFontDataCfg().toFontData());
        positionLabel = statusBar.getSectionLeft().addLabel("");
        documentLabel = statusBar.getSectionCenter().addLabel("");
        syntaxLabel = statusBar.getSectionRight().addLabel("");
        updateStatusBarFont();
    }

    /** Fixed width for the position label, so a wider column number never shifts the other sections. */
    private void updateStatusBarFont() {
        GC gc = new GC(positionLabel);
        int width;
        try {
            gc.setFont(statusBar.getBarFont());
            width = gc.textExtent("Ln 99999, Col 999").x + 8;
        } finally {
            gc.dispose();
        }
        positionLabel.setLayoutData(new RowData(width, SWT.DEFAULT));
        statusBar.requestLayout();
    }

    private void updateToolbar() {
        refreshSourceButton.setEnabled(editorReady && sourceVisible);
        saveButton.setEnabled(isUserEditable() && (dirty || filePath == null));
        saveAsButton.setEnabled(isUserEditable());
        replaceButton.setEnabled(isUserEditable());
        mcpModeButton.setSelection(mcpMode);
        mcpModeButton.setEnabled(mcpMode || (filePath != null && !dirty && selectedSessionAvailable()));
        mcpModeButton.setToolTipText("Save the document and choose an MCP session to enable collaboration. "
                + "MCP mode is read-only and automatically reloads external changes.");
        reloadButton.setEnabled(filePath != null);
        undoButton.setEnabled(isUserEditable() && canUndo);
        redoButton.setEnabled(isUserEditable() && canRedo);
    }

    // =========================================================================
    // WebView2 hosting
    // =========================================================================

    private void onWebViewReady() {
        webView.restrictToVirtualHost(VIRTUAL_BASE, this::handleResourceRequest);
        webView.addMessageListener(this::handleMessage);
        webView.setAcceleratorKeyFilter(this::allowAcceleratorKey);
        log.trace("Navigating to {}", VIRTUAL_BASE + "editor.html");
        webView.navigate(VIRTUAL_BASE + "editor.html");
    }

    /** Only called for URIs under VIRTUAL_BASE; DS_WebView2 refuses everything else. */
    private void handleResourceRequest(DS_WebView2.WebResourceRequestInfo request) {
        String uri = request.getUri();
        String relativePath = uri.substring(VIRTUAL_BASE.length());
        int query = relativePath.indexOf('?');
        if (query >= 0) relativePath = relativePath.substring(0, query);
        Path directory = getOwnerSubapp().editorResources();
        Path file = directory.resolve(relativePath).normalize();
        if (!file.startsWith(directory)) {
            log.warn("Blocked path traversal attempt: {}", relativePath);
            request.setResponse(403, "Forbidden", "text/plain", "Forbidden".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (!Files.exists(file)) {
            log.warn("ElogEditor resource missing: {}", file);
            request.setResponse(404, "Not Found", "text/plain", ("Not found: " + relativePath).getBytes(StandardCharsets.UTF_8));
            return;
        }
        try {
            byte[] body = Files.readAllBytes(file);
            int dot = relativePath.lastIndexOf('.');
            String mime = dot >= 0 ? MIME_TYPES.getOrDefault(relativePath.substring(dot).toLowerCase(Locale.ROOT),
                    "application/octet-stream") : "application/octet-stream";
            request.setResponse(200, "OK", mime, body);
            log.trace("Served ElogEditor resource {} ({} bytes)", relativePath, body.length);
        } catch (IOException ex) {
            log.error("Cannot read ElogEditor resource {}", file, ex);
            request.setResponse(500, "Error", "text/plain", ("Error: " + ex.getMessage()).getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Browser accelerators that must not reach the browser: they either mean an editor command
     * (save, find, tab switch) or would navigate or reload the page. Returns false to block.
     */
    private boolean allowAcceleratorKey(int virtualKey, boolean ctrl, boolean shift, boolean alt) {
        Runnable command = null;
        if (ctrl && !alt) {
            switch (virtualKey) {
                case 'S' -> command = () -> perform(Action.SAVE);
                case 'F' -> command = () -> perform(Action.FIND);
                case 'R' -> command = () -> perform(Action.REPLACE);
                case 'G' -> command = () -> perform(Action.GO_LINE);
                case 'B' -> command = this::goToDefinition;
                case 'Q' -> command = this::quickInformation;
                case 0x20 -> command = this::completeCode;
                case 0x73 -> command = () -> perform(Action.CLOSE);  // F4
                case 'P', 0x74 -> command = () -> {};                 // print, F5
                default -> { }
            }
        } else if (alt && !ctrl) {
            if (virtualKey == 0x76) command = this::findUsages;                       // F7
            else if (virtualKey == 0x25) command = () -> perform(Action.PREVIOUS_TAB);   // Left
            else if (virtualKey == 0x27) command = () -> perform(Action.NEXT_TAB);  // Right
        } else if (!ctrl) {
            if (virtualKey == 0x72) command = () -> findBar.find(shift);            // F3
            else if (virtualKey == 0x74 || virtualKey == 0x7B) command = () -> {};  // F5, F12
        }
        if (command == null) return true;
        Runnable run = command;
        getDisplay().asyncExec(() -> { if (!isDisposed()) run.run(); });
        return false;
    }

    private void handleMessage(String message) {
        JsonNode node;
        try {
            node = JSON.readTree(message);
        } catch (IOException ex) {
            log.error("Bad ElogEditor bridge message: {}", message, ex);
            return;
        }
        getDisplay().asyncExec(() -> {
            if (isDisposed()) return;
            switch (node.path("type").asText("")) {
                case "ready" -> onEditorReady();
                case "change" -> onContentMessage(node);
                case "cursor" -> onCursorMessage(node);
                case "scroll" -> topLine = node.path("top").asInt(topLine);
                case "focus" -> onFocusMessage(node.path("focused").asBoolean());
                case "key" -> onKeyMessage(node.path("name").asText(""));
                case "contextmenu" -> showContextMenu();
                case "assist" -> assistanceRequested(node);
                case "assistNavigate" -> navigateAssistance(node.path("id").asInt(-1), node.path("index").asInt(-1));
                case "error" -> getOwnerSubapp().showError(node.path("title").asText("ElogEditor"),
                        node.path("message").asText(""));
                default -> log.debug("Unknown ElogEditor bridge message: {}", node.path("type").asText());
            }
        });
    }

    private void onEditorReady() {
        editorReady = true;
        log.debug("ElogEditor ready for {}", getTitle());
        pushOptions();
        ObjectNode request = JSON.createObjectNode();
        request.put("text", content);
        request.put("caret", caretOffset);
        request.put("top", topLine);
        script("elogSetContent(" + request + ")");
        if (pendingSelectionEnd >= 0) {
            selectSourceRange(caretOffset, pendingSelectionEnd);
            pendingSelectionEnd = -1;
        }
        if (sourceVisible) refreshSource();
        updateToolbar();
        // No typing debounce on the initial load: an analysis finished while the page was still
        // loading is pushed as-is (the text cannot have changed yet), otherwise one starts right away.
        if (analysis != null || analysisError != null) pushAnalysis();
        else submitAnalysis();
        if (getFrameState() == FrameState.ACTIVE_FOCUS) focusEditor();
    }

    private void onContentMessage(JsonNode node) {
        canUndo = node.path("undo").asBoolean();
        canRedo = node.path("redo").asBoolean();
        String text = node.path("text").asText("");
        if (text.equals(content)) {
            updateToolbar();
            return;
        }
        content = text;
        documentChanged();
    }

    private void onCursorMessage(JsonNode node) {
        caretOffset = node.path("caret").asInt();
        caretLine = node.path("line").asInt();
        caretColumn = node.path("column").asInt();
        selectionStart = node.path("from").asInt();
        selectionEnd = node.path("to").asInt();
        updateStatus();
    }

    private void onFocusMessage(boolean focused) {
        editorFocused = focused;
        if (focused && getFrameState() != FrameState.ACTIVE_FOCUS) {
            // A click that lands directly in the browser child window fires no SWT Activate on this
            // frame, so activate it here; activate() ends with setFocus(), which moves keyboard focus
            // to the OLE host window, so hand it back to the document (as TinyMceEditorFrame does).
            getApp().activate(this);
            webView.setFocusInBrowser();
        }
        updateMenus();
    }

    private void onKeyMessage(String name) {
        switch (name) {
            case "save" -> perform(Action.SAVE);
            case "find" -> perform(Action.FIND);
            case "replace" -> perform(Action.REPLACE);
            case "findNext" -> findBar.find(false);
            case "findPrevious" -> findBar.find(true);
            case "goLine" -> perform(Action.GO_LINE);
            case "previousTab" -> perform(Action.PREVIOUS_TAB);
            case "nextTab" -> perform(Action.NEXT_TAB);
            case "close" -> perform(Action.CLOSE);
            default -> log.debug("Unknown ElogEditor key message: {}", name);
        }
    }

    private void script(String script) {
        if (!editorReady || webView == null || webView.isDisposed()) return;
        webView.executeScript(script, null);
    }

    /** Runs a script whose return value is a JSON object and delivers it on the SWT thread. */
    private void scriptResult(String script, Consumer<JsonNode> onResult) {
        if (!editorReady || webView == null || webView.isDisposed()) return;
        webView.executeScript(script, result -> getDisplay().asyncExec(() -> {
            if (isDisposed() || result == null) return;
            try {
                onResult.accept(JSON.readTree(result));
            } catch (IOException ex) {
                log.error("Bad ElogEditor script result: {}", result, ex);
            }
        }));
    }

    private static String jsonString(String value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** Reveal a 1-based source line; an opening WebView applies the selection after it is ready. */
    public void goToLine(int line) { goTo(line, 1); }

    /** Reveal a 1-based line and column; the column is clamped to the line's length. */
    public void goTo(int line, int column) {
        if (line < 1 || isDisposed()) return;
        int row = Math.min(line, lineCount()) - 1;
        topLine = Math.max(0, row - 3);
        int start = lineStart(row);
        int lineEnd = content.indexOf('\n', start);
        if (lineEnd < 0) lineEnd = content.length();
        int caret = Math.min(start + Math.max(0, column - 1), lineEnd);
        selectSourceRange(caret, caret);
        focusEditor();
    }

    void focusEditor() {
        if (webView == null || webView.isDisposed()) return;
        webView.setFocusInBrowser();
        script("elogFocus()");
    }

    // =========================================================================
    // Document of record
    // =========================================================================

    private static String normalize(String text) {
        return text.indexOf('\r') < 0 ? text : text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private String toFileText(String text) {
        return saved.delimiter().equals("\n") ? text : text.replace("\n", saved.delimiter());
    }

    int lineCount() {
        int count = 1;
        for (int i = content.indexOf('\n'); i >= 0; i = content.indexOf('\n', i + 1)) count++;
        return count;
    }

    private int lineStart(int line) {
        int offset = 0;
        for (int i = 0; i < line; i++) {
            int next = content.indexOf('\n', offset);
            if (next < 0) return content.length();
            offset = next + 1;
        }
        return offset;
    }

    /** Text of a 0-based line without its line ending. */
    String lineText(int line) {
        int start = lineStart(line);
        int end = content.indexOf('\n', start);
        return end < 0 ? content.substring(start) : content.substring(start, end);
    }

    String sourceText() { return content; }

    String assistanceProjectId() { return preferredAssistanceProject; }

    /** Choose the project whose context this tab uses when its file belongs to several projects. */
    void setAssistanceProjectId(String projectId) {
        if (projectId == null || projectId.equals(preferredAssistanceProject)) return;
        preferredAssistanceProject = projectId;
        saveDocumentSettings();
        updateStatus();
    }

    int selectionStart() { return selectionStart; }

    String selectionText() {
        int from = Math.max(0, Math.min(selectionStart, content.length()));
        int to = Math.max(from, Math.min(selectionEnd, content.length()));
        return content.substring(from, to);
    }

    /** Replace the browser document from Java, keeping the view for reloads. */
    private void setEditorText(String text, boolean keepView) {
        content = text;
        ObjectNode request = JSON.createObjectNode();
        request.put("text", content);
        request.put("keepView", keepView);
        request.put("caret", caretOffset);
        request.put("top", topLine);
        script("elogSetContent(" + request + ")");
        highlightedLine = -1;
        documentChanged();
    }

    void documentChanged() {
        highlightedLine = -1;
        revision++;
        assistanceRequestId = -1;
        assistanceResultId = -1;
        assistanceItems = List.of();
        analysis = null;
        analysisError = null;
        dirty = !content.equals(savedText);
        if (dirty) startBackupTimer();
        else stopBackupTimer();
        updateTabText();
        updateMenus();
        requestAnalysis();
        updateStatus();
    }

    // =========================================================================
    // Backups: on open, on Save As to a new path, and every 30 s while dirty
    // =========================================================================

    private void startBackupTimer() {
        if (backupTimerScheduled) return;
        backupTimerScheduled = true;
        getDisplay().timerExec(BACKUP_INTERVAL_MS, backupTick);
    }

    private void stopBackupTimer() {
        if (!backupTimerScheduled) return;
        backupTimerScheduled = false;
        getDisplay().timerExec(-1, backupTick);
    }

    private void onBackupTick() {
        backupTimerScheduled = false;
        if (isDisposed() || !dirty) return;
        writeBackup();
        startBackupTimer();
    }

    private void writeBackup() {
        if (filePath == null) return;
        if (content.equals(lastBackupContent)) {
            log.trace("Backup skipped, content unchanged: {}", filePath);
            return;
        }
        try {
            ElogBackup.write(getApp().getWorkingDirectory(), filePath, ElogFile.encode(toFileText(content), saved));
            lastBackupContent = content;
        } catch (IOException ex) {
            log.error("Backup failed for {}", filePath, ex);
        }
    }

    // =========================================================================
    // Analysis and highlighting
    // =========================================================================

    void requestAnalysis() {
        if (isDisposed()) return;
        getDisplay().timerExec(-1, analysisTimer);
        getDisplay().timerExec(Math.max(0, getOwnerSubapp().analysisDelayMs), analysisTimer);
    }

    /** Sends the text to ElogIdeWeb; the result comes back through {@link #applyAnalysis} or {@link #analysisFailed}. */
    private void submitAnalysis() {
        if (isDisposed()) return;
        getOwnerSubapp().analyze(this, revision, content);
    }

    /** A finished analysis of the current revision: colour the editor and update the syntax status. */
    void applyAnalysis(Analysis result) {
        analysis = result;
        analysisError = result.error();
        // Only a finished analysis changes the syntax status; typing leaves the last result on screen.
        syntaxStatus = result.summary();
        pushAnalysis();
        updateStatus();
    }

    /** The service could not be asked: keep the last colouring on screen, say so in the status bar. */
    void analysisFailed(String error) {
        analysisError = error;
        syntaxStatus = error;
        updateStatus();
    }

    private void pushAnalysis() {
        ObjectNode request = JSON.createObjectNode();
        ArrayNode spans = request.putArray("spans");
        ArrayNode ranges = request.putArray("ranges");
        ObjectNode pairs = request.putObject("pairs");
        if (analysis != null) {
            for (Analysis.Span span : analysis.spans()) spans.addArray().add(span.start()).add(span.end()).add(span.ink());
            for (Analysis.Range range : analysis.ranges()) ranges.addArray().add(range.start()).add(range.end());
            for (Map.Entry<Integer, Integer> pair : analysis.pairs().entrySet()) {
                pairs.put(Integer.toString(pair.getKey()), pair.getValue());
            }
        }
        script("elogApplyAnalysis(" + request + ")");
    }

    @Override
    public void onAppConfigChanged() {
        if (toolbar == null || toolbar.isDisposed()) return;
        toolbar.updateFont(getApp().getAppFontDataCfg().toFontData());
        statusBar.updateFont(getApp().getAppFontDataCfg().toFontData());
        if (checkBar != null && !checkBar.isDisposed()) checkBar.updateFont(getApp().getAppFontDataCfg().toFontData());
        updateStatusBarFont();
        sourcePane.updateFont(getOwnerSubapp().editorFont.toFontData());
        pushOptions();
    }

    private void pushOptions() {
        ElogEditorSubapp owner = getOwnerSubapp();
        FontData font = owner.editorFont.toFontData();
        ObjectNode options = JSON.createObjectNode();
        options.put("fontFamily", "\"" + font.getName().replace("\"", "") + "\", Consolas, \"Courier New\", monospace");
        options.put("fontSize", Math.max(6, font.getHeight()));
        options.put("ligatures", owner.fontLigatures);
        options.put("lineHeightPercent", 100 + Math.max(0, Math.min(owner.lineSpacingPercent, 200)));
        options.put("tabWidth", Math.max(1, Math.min(owner.tabWidth, 16)));
        options.put("readOnly", !isUserEditable());
        ObjectNode colors = options.putObject("colors");
        colors.put("keyword", color(owner.keywordColor, "#000080"));
        colors.put("predicate", color(owner.predicateColor, "#660E7A"));
        colors.put("comment", color(owner.commentColor, "#667766"));
        colors.put("string", color(owner.stringColor, "#067D17"));
        colors.put("number", color(owner.numberColor, "#1750A5"));
        colors.put("operator", color(owner.operatorColor, "#505050"));
        script("elogSetOptions(" + options + ")");
    }

    private static String color(String value, String fallback) {
        if (value != null && value.matches("#[0-9A-Fa-f]{6}")) return value;
        log.warn("Invalid ElogEditor color {}; using {}", value, fallback);
        return fallback;
    }

    // =========================================================================
    // MCP collaboration
    // =========================================================================

    boolean isUserEditable() { return !mcpMode; }

    boolean isMcpMode() { return mcpMode; }

    boolean allowsGuidedReading(String sessionId) {
        return !isDisposed() && filePath != null && mcpMode && sessionId != null
                && sessionId.equals(collaborationSessionId);
    }

    Integer highlightedRow() { return highlightedLine < 0 ? null : highlightedLine + 1; }

    private Path documentSettingsPath() {
        String key = UUID.nameUUIDFromBytes(filePath.toUri().toString()
                .getBytes(StandardCharsets.UTF_8)).toString();
        return getApp().getConfigDirectory().resolve("ElogEditorFiles").resolve(key + ".json");
    }

    private void saveDocumentSettings() {
        if (filePath == null) return;
        saveCfg(documentSettingsPath());
    }

    void refreshSessions() {
        if (isDisposed() || sessionCombo == null || sessionCombo.isDisposed()) return;
        List<McpSessionProvider.Session> current = getOwnerSubapp().collaborationSessions();
        if (!current.equals(sessions) || sessionCombo.getItemCount() == 0) {
            sessions = List.copyOf(current);
            sessionCombo.removeAll();
            sessionCombo.add(collaborationSessionId != null && !selectedSessionAvailable()
                    ? "Selected session unavailable" : "Choose MCP session...");
            for (McpSessionProvider.Session session : sessions) {
                String id = session.id().substring(session.id().lastIndexOf(':') + 1);
                sessionCombo.add(session.label() + " [" + id.substring(0, Math.min(8, id.length())) + "]");
            }
            selectCurrentSession();
        }
        if (!selectedSessionAvailable()) clearHighlight();
        updateToolbar();
        updateStatus();
    }

    private boolean selectedSessionAvailable() {
        for (McpSessionProvider.Session session : sessions) {
            if (session.id().equals(collaborationSessionId)) return true;
        }
        return false;
    }

    private void selectCurrentSession() {
        int selected = 0;
        String label = collaborationSessionId == null ? "Choose a collaboration session"
                : "Selected session unavailable: " + collaborationSessionId;
        for (int i = 0; i < sessions.size(); i++) {
            if (sessions.get(i).id().equals(collaborationSessionId)) {
                selected = i + 1;
                label = sessions.get(i).label() + "\n" + collaborationSessionId;
                break;
            }
        }
        sessionCombo.select(selected);
        sessionCombo.setToolTipText(label);
    }

    private void sessionChosen(Event event) {
        int index = sessionCombo.getSelectionIndex() - 1;
        collaborationSessionId = index >= 0 && index < sessions.size() ? sessions.get(index).id() : null;
        clearHighlight();
        sessionCombo.setItem(0, "Choose MCP session...");
        selectCurrentSession();
        saveDocumentSettings();
        updateToolbar();
        updateStatus();
        log.debug("Elog collaboration session for {}: {}", filePath, collaborationSessionId);
    }

    private void mcpModeChanged(Event event) {
        boolean requested = mcpModeButton.getSelection();
        refreshSessions();
        if (requested && (dirty || filePath == null || !selectedSessionAvailable())) {
            getOwnerSubapp().showError("Cannot enable MCP mode",
                    "Save the document and choose an available MCP session first.");
            updateToolbar();
            return;
        }
        // Read before changing modes, so a stale buffer never becomes editable or receives a marker.
        try {
            synchronizeFromDisk();
        } catch (IOException ex) {
            recordExternalError(ex);
            getOwnerSubapp().showError("Cannot change MCP mode", ex.getMessage());
            updateToolbar();
            return;
        }
        mcpMode = requested;
        clearHighlight();
        applyMcpMode();
        saveDocumentSettings();
        log.debug("Elog MCP mode for {}: {}", filePath, mcpMode);
    }

    private void applyMcpMode() {
        pushOptions();
        findBar.setEditingEnabled(isUserEditable());
        refreshProtection();
        updateMenus();
        updateStatus();
    }

    private void refreshProtection() {
        if (protectedPath != null && (mcpMode || !protectedPath.equals(filePath))) {
            GlobalsSharedBetweenSubapps.unprotectFile(protectedPath);
            protectedPath = null;
        }
        if (!mcpMode && filePath != null && protectedPath == null) {
            GlobalsSharedBetweenSubapps.protectFile(filePath);
            protectedPath = filePath;
        }
    }

    private void clearHighlight() {
        if (highlightedLine < 0) return;
        highlightedLine = -1;
        script("elogHighlightRow({row: null})");
    }

    ElogEditorSubapp.HighlightResult highlightRow(String sessionId, Integer row, boolean reveal) throws IOException {
        refreshSessions();
        if (!mcpMode) throw new IllegalStateException("MCP mode is disabled for this file.");
        if (!Objects.equals(sessionId, collaborationSessionId)) {
            throw new IllegalStateException("This MCP session is not selected for this file.");
        }
        if (!selectedSessionAvailable()) throw new IllegalStateException("The selected MCP session is closed.");
        if (row == null) {
            clearHighlight();
            updateStatus();
            return new ElogEditorSubapp.HighlightResult(lineCount(), null);
        }
        try {
            synchronizeFromDisk();
        } catch (IOException ex) {
            recordExternalError(ex);
            throw ex;
        }
        if (row < 1 || row > lineCount()) {
            throw new IllegalArgumentException("Row " + row + " is outside 1.." + lineCount() + ".");
        }
        if (reveal) {
            getApp().showAndActivateFrame(this);
            // Activation can reload the file again through the frame's focus callback.
            if (externalError != null) throw new IOException(externalError);
            if (row > lineCount()) {
                throw new IllegalArgumentException("Row " + row + " is outside 1.." + lineCount() + ".");
            }
        }
        highlightedLine = row - 1;
        script("elogHighlightRow({row: " + row + ", reveal: " + reveal + "})");
        updateStatus();
        log.debug("Elog highlight {} row {} for {}", filePath, row, sessionId);
        return new ElogEditorSubapp.HighlightResult(lineCount(), lineText(highlightedLine));
    }

    // =========================================================================
    // Status
    // =========================================================================

    void updateStatus() {
        if (positionLabel == null || positionLabel.isDisposed()) return;
        String delimiter = saved.delimiter().equals("\r\n") ? "CRLF" : saved.delimiter().equals("\n") ? "LF" : "CR";
        String grammarStatus = getOwnerSubapp().grammarStatus();
        String firstGrammarLine = grammarStatus.split("\n", 2)[0];
        String projectStatus = getOwnerSubapp().projectStatus(filePath, preferredAssistanceProject);
        String tooltip = (filePath == null ? getTitle() : filePath.toString()) + "\n" + grammarStatus + "\n" + projectStatus;
        boolean changed = setLabel(positionLabel, "Ln " + (caretLine + 1) + ", Col " + (caretColumn + 1), tooltip);
        changed |= setLabel(documentLabel, saved.charset().name() + "  " + delimiter + "   " + projectStatus
                + (mcpMode ? "   MCP mode (read-only)" : "")
                + (mcpMode && !selectedSessionAvailable() ? "   MCP SESSION UNAVAILABLE" : "")
                + (highlightedLine >= 0 ? "   MCP row " + (highlightedLine + 1) : "")
                + (externalError != null ? "   Reload failed: " + externalError
                        : externalChange ? "   FILE CHANGED ON DISK" : ""), tooltip);
        changed |= setLabel(syntaxLabel, syntaxStatus.isEmpty() ? firstGrammarLine
                : syntaxStatus + "   " + firstGrammarLine, tooltip);
        if (changed) statusBar.layout(true, true);
    }

    /** RowLayout does not resize a label on setText, so report whether a relayout is needed. */
    private static boolean setLabel(Label label, String value, String tooltip) {
        label.setToolTipText(tooltip);
        if (value.equals(label.getText())) return false;
        label.setText(value);
        return true;
    }

    private void showDetails() {
        StringBuilder message = new StringBuilder(getOwnerSubapp().grammarStatus());
        message.append("\n\nSyntax checks use the grammar of ElogIdeWeb at ").append(getOwnerSubapp().serverUrl()).append('.');
        if (analysisError != null) message.append("\n").append(analysisError);
        if (analysis != null) {
            for (Analysis.Issue issue : analysis.issues()) {
                message.append("\n").append(issue.message());
                if (message.length() > 12000) break;
            }
            if (analysis.issues().isEmpty()) message.append("\nNo syntax issues.");
        }
        MessageBox dialog = new MessageBox(getShell(), SWT.OK | SWT.ICON_INFORMATION);
        dialog.setText("ElogEditor syntax");
        dialog.setMessage(message.toString());
        dialog.open();
    }

    // =========================================================================
    // File synchronization
    // =========================================================================

    void checkExternalChange() {
        if (filePath == null || isDisposed()) return;
        try {
            if (mcpMode) synchronizeFromDisk();
            else {
                externalChange = !ElogFile.unchanged(filePath, saved);
                externalError = null;
                updateStatus();
            }
        } catch (IOException ex) {
            recordExternalError(ex);
        }
    }

    private void recordExternalError(IOException ex) {
        if (!Objects.equals(externalError, ex.getMessage())) log.warn("Cannot reload Elog file {}", filePath, ex);
        externalChange = true;
        externalError = ex.getMessage() == null ? ex.toString() : ex.getMessage();
        clearHighlight();
        updateStatus();
    }

    private void synchronizeFromDisk() throws IOException {
        if (dirty) throw new IOException("The editor has unsaved changes.");
        ElogFile.Contents replacement = ElogFile.read(filePath);
        if (!Arrays.equals(saved.bytes(), replacement.bytes())) replaceFromDisk(replacement);
        externalChange = false;
        externalError = null;
        updateStatus();
    }

    private void replaceFromDisk(ElogFile.Contents replacement) {
        saved = replacement;
        savedText = normalize(replacement.text());
        externalChange = false;
        externalError = null;
        setEditorText(savedText, true);
    }

    String delimiter() { return saved.delimiter(); }

    public boolean saveDocument() {
        if (!isUserEditable()) return false;
        return filePath == null ? saveAs() : saveTo(filePath);
    }

    public boolean saveAs() {
        if (!isUserEditable()) return false;
        FileDialog dialog = new FileDialog(getShell(), SWT.SAVE);
        dialog.setText("Save Elog document");
        dialog.setFilterExtensions(new String[]{"*.elog", "*.*"});
        dialog.setFilterNames(new String[]{"Elog documents (*.elog)", "All files"});
        dialog.setOverwrite(true);
        dialog.setFileName(filePath == null ? "Untitled-" + untitledNumber + ".elog" : filePath.getFileName().toString());
        if (filePath != null) dialog.setFilterPath(filePath.getParent().toString());
        else if (!getOwnerSubapp().lastDirectory.isEmpty()) dialog.setFilterPath(getOwnerSubapp().lastDirectory);
        String selected = dialog.open();
        return selected != null && saveTo(Path.of(selected));
    }

    private boolean saveTo(Path target) {
        if (!isUserEditable()) return false;
        try {
            Path path = ElogFile.canonicalPath(target);
            ElogEditorFrame other = getOwnerSubapp().findOpen(path);
            if (other != null && other != this) {
                getOwnerSubapp().showError("File already open", "This file is open in another ElogEditor tab:\n" + path);
                return false;
            }
            if (path.equals(filePath) && !ElogFile.unchanged(path, saved)
                    && !confirm("File changed on disk", "Overwrite the external changes to\n" + path + "?")) return false;
            ElogFile.Contents written = ElogFile.write(path, toFileText(content), saved);
            Path previousPath = filePath;
            saved = written;
            savedText = content;
            filePath = path;
            dirty = false;
            externalChange = false;
            externalError = null;
            refreshProtection();
            saveDocumentSettings();
            getOwnerSubapp().pathChanged(this, previousPath, path);
            stopBackupTimer();
            if (!path.equals(previousPath)) {
                lastBackupContent = null;
                writeBackup();
            }
            updateTabText();
            updateMenus();
            updateStatus();
            log.info("Saved Elog document {}", path);
            return true;
        } catch (IOException ex) {
            log.error("Cannot save Elog document {}", target, ex);
            getOwnerSubapp().showError("Cannot save file", target + "\n\n" + ex.getMessage());
            return false;
        }
    }

    private boolean confirm(String title, String message) {
        MessageBox dialog = new MessageBox(getShell(), SWT.ICON_QUESTION | SWT.YES | SWT.NO);
        dialog.setText(title);
        dialog.setMessage(message);
        return dialog.open() == SWT.YES;
    }

    void reloadFromDisk() {
        if (filePath == null) return;
        if (dirty && !confirm("Reload file", "Discard unsaved changes to " + getTitle() + "?")) return;
        try {
            replaceFromDisk(ElogFile.read(filePath));
        } catch (IOException ex) {
            log.error("Cannot reload Elog document {}", filePath, ex);
            getOwnerSubapp().showError("Cannot reload file", ex.getMessage());
        }
    }

    @Override
    public boolean isDirty() { return dirty; }

    @Override
    public void save(Runnable onComplete) {
        saveDocument();
        onComplete.run();
    }

    @Override
    public void revertToSaved() { setEditorText(savedText, true); }

    @Override
    public void handleCloseRequest() { close(); }

    @Override
    public com.fasterxml.jackson.databind.node.ObjectNode getPersistenceSuffix() {
        saveInnerUISettings();
        return super.getPersistenceSuffix();
    }

    @Override
    public void saveInnerUISettings() {
        // caretOffset and topLine are kept current by the cursor and scroll messages.
        rememberSourceWeights();
        rememberCheckWeights();
    }

    void restorePosition(int caret, int top) {
        caretOffset = Math.max(0, caret);
        topLine = Math.max(0, top);
        script("elogSetView({caret: " + caretOffset + ", top: " + topLine + "})");
    }

    // =========================================================================
    // Focus, menus and actions
    // =========================================================================

    @Override
    public void onFrameStateChanged(FrameStateTransition transition) {
        if (transition.gainedFocus()) {
            getApp().getMenu().setRedoAccelerator(SWT.CTRL | SWT.SHIFT | 'Z', "Ctrl+Shift+Z");
            SnippetsFrame.registerSnippetTarget(this);
            updateMenus();
            checkExternalChange();
        } else if (transition.lostFocus()) {
            releaseMenus();
        }
    }

    void focusChanged(Event event) { updateMenus(); }

    void updateMenus() {
        if (toolbar == null || isDisposed()) return;
        updateToolbar();
        if (getFrameState() != FrameState.ACTIVE_FOCUS) return;
        BaseAppMenu menu = getApp().getMenu();
        getApp().setSaveHandler(getOwnerSubapp()::saveAll);
        menu.setSaveAsHandler(isUserEditable() ? this::saveAs : null);
        boolean rawSourceFocus = sourcePane.isTextFocused();
        boolean searchFocus = getDisplay().getFocusControl() instanceof Text;
        boolean sourceFocus = editorFocused && !rawSourceFocus && !searchFocus;
        menu.setUndoHandler(sourceFocus && canUndo && isUserEditable() ? () -> perform(Action.UNDO) : null);
        menu.setRedoHandler(sourceFocus && canRedo && isUserEditable() ? () -> perform(Action.REDO) : null);
        menu.setCutHandler(searchFocus || (sourceFocus && isUserEditable()) ? this::cut : null);
        menu.setCopyHandler(searchFocus || sourceFocus || rawSourceFocus ? this::copy : null);
        menu.setPasteHandler(searchFocus || (sourceFocus && isUserEditable()) ? this::paste : null);
        menu.setSelectAllHandler(searchFocus || sourceFocus || rawSourceFocus ? this::selectAll : null);
    }

    private void releaseMenus() {
        BaseAppMenu menu = getApp().getMenu();
        getApp().setSaveHandler(null);
        menu.setSaveAsHandler(null);
        menu.setUndoHandler(null);
        menu.setRedoHandler(null);
        menu.setCutHandler(null);
        menu.setCopyHandler(null);
        menu.setPasteHandler(null);
        menu.setSelectAllHandler(null);
        menu.setRedoAccelerator(SWT.CTRL | 'Y', "Ctrl+Y");
    }

    void perform(Action action) {
        if (action.requiresEditing && !isUserEditable()) return;
        if (findBar == null) return;  // widgets not built yet
        switch (action) {
            case CUT -> cut();
            case COPY -> copy();
            case PASTE -> paste();
            case FIND -> findBar.show(false);
            case REPLACE -> findBar.show(true);
            case GO_LINE -> new GoToLine().open();
            case COMPLETE -> completeCode();
            case DEFINITION -> goToDefinition();
            case INFORMATION -> quickInformation();
            case USAGES -> findUsages();
            case PROJECTS -> getOwnerSubapp().showProjects();
            case PREVIOUS_TAB -> switchTab(-1);
            case NEXT_TAB -> switchTab(1);
            case SAVE -> getOwnerSubapp().saveAll();
            case RELOAD -> reloadFromDisk();
            case CLOSE -> { if (canClose()) handleCloseRequest(); }
            default -> {
                script("elogAction(" + jsonString(action.script) + ")");
                focusEditor();
            }
        }
    }

    /** Selection, or the caret line including its line break when nothing is selected. */
    private int[] copyRange() {
        if (selectionEnd > selectionStart) return new int[]{selectionStart, selectionEnd};
        int start = lineStart(caretLine);
        int end = content.indexOf('\n', start);
        return new int[]{start, end < 0 ? content.length() : end + 1};
    }

    private void cut() {
        if (getDisplay().getFocusControl() instanceof Text field) { field.cut(); return; }
        if (!isUserEditable()) return;
        int[] range = copyRange();
        if (range[1] <= range[0]) return;
        toClipboard(content.substring(range[0], range[1]));
        script("elogDeleteRange({from: " + range[0] + ", to: " + range[1] + "})");
        focusEditor();
    }

    private void copy() {
        if (getDisplay().getFocusControl() instanceof Text field) { field.copy(); return; }
        if (sourcePane.isTextFocused()) { sourcePane.copy(); return; }
        int[] range = copyRange();
        if (range[1] > range[0]) toClipboard(content.substring(range[0], range[1]));
        focusEditor();
    }

    private void paste() {
        if (getDisplay().getFocusControl() instanceof Text field) { field.paste(); return; }
        if (!isUserEditable()) return;
        Clipboard clipboard = new Clipboard(getDisplay());
        try {
            Object value = clipboard.getContents(TextTransfer.getInstance());
            if (value instanceof String text && !text.isEmpty()) {
                ObjectNode request = JSON.createObjectNode();
                request.put("text", normalize(text));
                script("elogInsert(" + request + ")");
            }
        } finally {
            clipboard.dispose();
        }
        focusEditor();
    }

    private void selectAll() {
        if (getDisplay().getFocusControl() instanceof Text field) field.selectAll();
        else if (sourcePane.isTextFocused()) sourcePane.selectAll();
        else perform(Action.SELECT_ALL);
    }

    private void toClipboard(String text) {
        Clipboard clipboard = new Clipboard(getDisplay());
        try {
            clipboard.setContents(new Object[]{text.replace("\n", "\r\n")}, new Transfer[]{TextTransfer.getInstance()});
        } finally {
            clipboard.dispose();
        }
    }

    @Override
    public boolean acceptsSnippets() { return isUserEditable(); }

    @Override
    public void insertSnippet(String snippet) {
        if (!isUserEditable() || snippet == null) return;
        ObjectNode request = JSON.createObjectNode();
        request.put("text", normalize(snippet));
        script("elogInsert(" + request + ")");
        getApp().activate(this);
        focusEditor();
    }

    private void switchTab(int direction) {
        List<ElogEditorFrame> editors = new ArrayList<>();
        for (CTabItem item : getPanel().getItems()) {
            if (item.getControl() instanceof ElogEditorFrame editor) editors.add(editor);
        }
        if (editors.size() < 2) return;
        int index = editors.indexOf(this);
        ElogEditorFrame target = editors.get((index + direction + editors.size()) % editors.size());
        getApp().showAndActivateFrame(target);
        target.focusEditor();
    }

    // =========================================================================
    // Find and replace, driven by ElogFindBar
    // =========================================================================

    void find(String query, boolean matchCase, boolean backwards, boolean fromAnchor, int anchor,
              Consumer<FindResult> onResult) {
        ObjectNode request = JSON.createObjectNode();
        request.put("query", query);
        request.put("matchCase", matchCase);
        request.put("backwards", backwards);
        request.put("fromAnchor", fromAnchor);
        request.put("anchor", anchor);
        scriptResult("elogFind(" + request + ")", node -> onResult.accept(
                new FindResult(node.path("found").asBoolean(), node.path("wrapped").asBoolean())));
    }

    void replaceOne(String query, boolean matchCase, String replacement, Consumer<FindResult> onResult) {
        if (!isUserEditable()) return;
        ObjectNode request = JSON.createObjectNode();
        request.put("query", query);
        request.put("matchCase", matchCase);
        request.put("replacement", replacement);
        scriptResult("elogReplaceOne(" + request + ")", node -> onResult.accept(
                new FindResult(node.path("found").asBoolean(), node.path("wrapped").asBoolean())));
    }

    void replaceAll(String query, boolean matchCase, String replacement, Consumer<Integer> onCount) {
        if (!isUserEditable()) return;
        ObjectNode request = JSON.createObjectNode();
        request.put("query", query);
        request.put("matchCase", matchCase);
        request.put("replacement", replacement);
        scriptResult("elogReplaceAll(" + request + ")", node -> onCount.accept(node.path("count").asInt()));
    }


    private void completeCode() {
        if (isUserEditable()) script("elogRequestAssistance('complete')");
    }

    private void goToDefinition() { script("elogRequestAssistance('definition')"); }

    private void quickInformation() { script("elogRequestAssistance('hover')"); }

    private void findUsages() { script("elogRequestAssistance('usages')"); }

    private void assistanceRequested(JsonNode request) {
        String kind = request.path("kind").asText("");
        if (!Set.of("complete", "definition", "hover", "usages").contains(kind)) return;
        if (kind.equals("complete") && !isUserEditable()) return;
        assistanceRequestId = request.path("id").asInt(-1);
        getOwnerSubapp().requestAssistance(this, kind, request.path("offset").asInt(caretOffset),
                assistanceRequestId, request.path("version").asInt());
    }

    void receiveAssistance(int requestId, int version, AssistResult result) {
        if (requestId != assistanceRequestId) return;
        assistanceResultId = requestId;
        assistanceItems = result.items();
        ObjectNode response = JSON.createObjectNode();
        response.put("id", requestId);
        response.put("version", version);
        response.put("kind", result.kind());
        response.put("from", result.from());
        response.put("to", result.to());
        response.put("message", result.message());
        ArrayNode items = response.putArray("items");
        for (AssistResult.Item item : result.items()) {
            ObjectNode entry = items.addObject();
            entry.put("label", item.label());
            entry.put("insertText", item.insertText());
            entry.put("detail", item.detail());
            entry.put("canNavigate", item.navigable());
        }
        script("elogShowAssistance(" + response + ")");
    }

    /**
     * Offsets of a navigable item refer to the text ElogIdeWeb resolved against: the disk, or the
     * unsaved buffer this editor sent along. A target that changed since is handled by clamping.
     */
    private void navigateAssistance(int requestId, int index) {
        if (requestId != assistanceResultId || index < 0 || index >= assistanceItems.size()) return;
        AssistResult.Item item = assistanceItems.get(index);
        if (!item.navigable()) return; // Keywords and package suggestions have no declaration.
        ElogEditorFrame target = item.file().equals(filePath) ? this : getOwnerSubapp().openFile(item.file());
        if (target == null) return; // openFile has already reported a read failure.
        target.preferredAssistanceProject = getOwnerSubapp().contextProjectId(filePath, preferredAssistanceProject);
        target.selectSourceRange(item.start(), item.end());
        target.updateStatus();
        target.focusEditor();
    }

    private void selectSourceRange(int start, int end) {
        caretOffset = Math.max(0, Math.min(start, content.length()));
        int selectionTo = Math.max(caretOffset, Math.min(end, content.length()));
        if (!editorReady) {
            pendingSelectionEnd = selectionTo;
            return;
        }
        script("elogSelectSourceRange({from:" + caretOffset + ",to:" + selectionTo + "})");
    }

    // =========================================================================
    // Context menu
    // =========================================================================

    private void createContextMenu() {
        contextMenu = new Menu(getShell(), SWT.POP_UP);
        addContextActions(contextMenu, Action.UNDO, Action.REDO);
        new MenuItem(contextMenu, SWT.SEPARATOR);
        addContextActions(contextMenu, Action.CUT, Action.COPY, Action.PASTE, Action.SELECT_ALL);
        new MenuItem(contextMenu, SWT.SEPARATOR);
        Menu lines = contextSubmenu("Lines and comments");
        addContextActions(lines, Action.DUPLICATE, Action.DELETE_LINE, Action.MOVE_UP, Action.MOVE_DOWN,
                Action.INDENT, Action.UNINDENT, Action.LINE_COMMENT, Action.BLOCK_COMMENT,
                Action.JOIN_LINES, Action.NEW_LINE, Action.NEW_LINE_BEFORE);
        Menu selection = contextSubmenu("Selection and navigation");
        addContextActions(selection, Action.EXTEND, Action.SHRINK, Action.MATCH_BRACKET, Action.GO_LINE,
                Action.PREVIOUS_TAB, Action.NEXT_TAB);
        addContextActions(contextMenu, Action.FIND, Action.REPLACE);
        new MenuItem(contextMenu, SWT.SEPARATOR);
        addContextActions(contextMenu, Action.COMPLETE, Action.DEFINITION, Action.INFORMATION, Action.USAGES, Action.PROJECTS);
        new MenuItem(contextMenu, SWT.SEPARATOR);
        ligaturesMenuItem = new MenuItem(contextMenu, SWT.CHECK);
        ligaturesMenuItem.setText("Ligatures");
        ligaturesMenuItem.addListener(SWT.Selection, this::ligaturesChanged);
        new MenuItem(contextMenu, SWT.SEPARATOR);
        addContextActions(contextMenu, Action.SAVE, Action.RELOAD, Action.CLOSE);
        contextMenu.addListener(SWT.Show, event -> updateContextMenu(contextMenu));
    }

    private void ligaturesChanged(Event event) {
        getOwnerSubapp().setFontLigatures(((MenuItem) event.widget).getSelection());
    }

    private Menu contextSubmenu(String label) {
        MenuItem item = new MenuItem(contextMenu, SWT.CASCADE);
        item.setText(label);
        Menu submenu = new Menu(contextMenu);
        item.setMenu(submenu);
        return submenu;
    }

    private void addContextActions(Menu menu, Action... actions) {
        for (Action action : actions) {
            MenuItem item = new MenuItem(menu, SWT.PUSH);
            item.setText(action.label);
            item.setData(action);
            item.addListener(SWT.Selection, event -> perform((Action) event.widget.getData()));
        }
    }

    /** The browser owns right-clicks, so the bridge reports them and the SWT menu opens at the cursor. */
    private void showContextMenu() {
        if (contextMenu == null || contextMenu.isDisposed()) return;
        Point cursor = getDisplay().getCursorLocation();
        contextMenu.setLocation(cursor.x, cursor.y);
        contextMenu.setVisible(true);
    }

    private void updateContextMenu(Menu menu) {
        if (menu == contextMenu) ligaturesMenuItem.setSelection(getOwnerSubapp().fontLigatures);
        for (MenuItem item : menu.getItems()) {
            if (item.getMenu() != null) updateContextMenu(item.getMenu());
            Action action = (Action) item.getData();
            if (action == null) continue;
            item.setEnabled(isUserEditable() || !action.requiresEditing);
            if (action == Action.UNDO) item.setEnabled(isUserEditable() && canUndo);
            else if (action == Action.REDO) item.setEnabled(isUserEditable() && canRedo);
            else if (action == Action.RELOAD) item.setEnabled(filePath != null);
        }
    }

    // =========================================================================
    // Go to line
    // =========================================================================

    private final class GoToLine {
        private Shell dialog;
        private Text input;
        private Label error;

        void open() {
            dialog = new Shell(getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
            dialog.setText("Go to line");
            dialog.setLayout(new GridLayout(2, false));
            new Label(dialog, SWT.NONE).setText("Line[:column]");
            input = new Text(dialog, SWT.BORDER);
            GridData data = new GridData(SWT.FILL, SWT.CENTER, true, false);
            data.widthHint = 160;
            input.setLayoutData(data);
            input.setText(Integer.toString(caretLine + 1));
            input.selectAll();
            error = new Label(dialog, SWT.NONE);
            error.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 2, 1));
            Button go = new Button(dialog, SWT.PUSH);
            go.setText("Go");
            go.addListener(SWT.Selection, this::apply);
            Button cancel = new Button(dialog, SWT.PUSH);
            cancel.setText("Cancel");
            cancel.addListener(SWT.Selection, event -> dialog.close());
            dialog.setDefaultButton(go);
            dialog.pack();
            Rectangle parent = getShell().getBounds();
            Point size = dialog.getSize();
            dialog.setLocation(parent.x + (parent.width - size.x) / 2, parent.y + (parent.height - size.y) / 2);
            dialog.open();
            input.setFocus();
        }

        private void apply(Event event) {
            try {
                String[] parts = input.getText().trim().split(":", -1);
                if (parts.length > 2) throw new NumberFormatException();
                int line = Integer.parseInt(parts[0]) - 1;
                int column = parts.length == 2 ? Integer.parseInt(parts[1]) - 1 : 0;
                if (line < 0 || line >= lineCount() || column < 0) throw new NumberFormatException();
                script("elogGoTo({line: " + line + ", column: " + column + "})");
                dialog.close();
                focusEditor();
            } catch (NumberFormatException ex) {
                error.setText("Enter a line from 1 to " + lineCount() + ".");
                dialog.pack();
            }
        }
    }

    // =========================================================================
    // Disposal
    // =========================================================================

    private void disposeResources(Event event) {
        saveDocumentSettings();
        if (protectedPath != null) GlobalsSharedBetweenSubapps.unprotectFile(protectedPath);
        getDisplay().timerExec(-1, analysisTimer);
        stopBackupTimer();
        if (getFrameState() == FrameState.ACTIVE_FOCUS) releaseMenus();
        if (SnippetsFrame.getSnippetTarget() == this) SnippetsFrame.registerSnippetTarget(null);
        if (toolbar != null) toolbar.getBarFont().dispose();
        if (statusBar != null) statusBar.getBarFont().dispose();
        if (checkBar != null) checkBar.getBarFont().dispose();
        if (contextMenu != null && !contextMenu.isDisposed()) contextMenu.dispose();
        getOwnerSubapp().onFrameClosed(this);
    }
}
