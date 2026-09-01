package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.core.ContentFrame;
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
import com.sodol.japp.subapps.claude.ClaudeSubapp;
import com.sodol.japp.subapps.default_subapp.snippets.SnippetsFrame;
import com.sodol.japp.subapps.terminal.TerminalControl;
import com.sodol.japp.webview2.DS_WebView2;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.CTabFolder;
import org.eclipse.swt.custom.CTabItem;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.DirectoryDialog;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.swt.widgets.Label;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A session frame that runs Claude Code <em>interactively</em> in a real terminal
 * (Windows ConPTY) — the native CC TUI embedded in the HeadlessRider shell.
 *
 * <p>Sibling to {@link HeadlessRiderFrame}: it reuses the same project-management
 * surface (working directory, model, permission mode, MCP sandbox dirs, system prompt,
 * the chat DB / session list, per-project defaults) but the execution backend is the
 * interactive {@code claude} process rather than the headless {@link ClaudeCodeSession}
 * ({@code claude --print}). We do <em>not</em> track/parse/replay the conversation — the
 * TUI shows it, and {@code --resume} replays Claude Code's own transcript.</p>
 *
 * <p>The session file holds only a header (no NDJSON message lines), so rename /
 * remove-directory / index-rebuild keep working. Both runners drive Claude Code with
 * the same {@code --session-id}/{@code --resume <uuid>}, so a session created here can
 * be reopened with {@link HeadlessRiderFrame} and vice versa.</p>
 */
public class ClaudeCodeUiFrame extends ContentFrame implements DS_SingleRowCfg {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper mapper = new ObjectMapper();

    private static final String BLURBS_FILE = "hr_blurbs.json"; // shared with HeadlessRiderFrame
    // "default" means: pass no --model flag, let Claude Code use its configured default.
    private static final String DEFAULT_MODEL = "default";
    private static final String DEFAULT_PERMISSION_MODE = "acceptEdits";

    // How long to wait for Claude Code to write its transcript + bridge-session line.
    private static final long BRIDGE_WAIT_TIMEOUT_MS = 30_000;
    private static final long BRIDGE_POLL_INTERVAL_MS = 500;

    // Persisted via the base ContentFrame @DS_ORM suffix mechanism (restore-by-uuid).
    @DS_ORM protected String frameUuid;
    @DS_ORM protected int displayNumber;
    @DS_ORM protected String chatName;
    @DS_ORM protected String workingDirectory;

    // Launch configuration — restored from the session-file header, not @DS_ORM.
    private String systemPrompt;
    private String initialPrompt;
    private String model = DEFAULT_MODEL;
    private String permissionMode = DEFAULT_PERMISSION_MODE;
    private boolean debug = false; // pass the CLI's --debug flag (CC writes its own debug log)
    // How the custom system prompt is applied: NONE (CC default) / APPEND / REPLACE.
    private SystemPromptMode promptMode = SystemPromptMode.REPLACE;
    // Allowed Claude Code built-in tools — drives --tools / --allowed-tools at launch.
    // Stored in the session-file header (not @DS_ORM); editable from Properties, effective
    // after the next resume. Defaults to the historical read-mostly set.
    private List<String> allowedTools = CcBuiltinTools.DEFAULT;
    // App->CC channel: when on, a per-session hr-channel stdio MCP server is added to the
    // CLI mcp-config and CC is launched with --dangerously-load-development-channels so it
    // registers the channel. Stored in the header (not @DS_ORM); effective after next resume.
    private boolean channelEnabled = true;
    // Per-session "tracked files": double-clicking an entry in the Tracked files tab inserts
    // "re-read <path>" into the input box. Stored in the header (not @DS_ORM); pure UI state,
    // so changes take effect immediately (nothing is read at launch).
    private List<String> trackedFiles = new ArrayList<>();

    private Path sessionFile;
    private SessionMcpConfig mcpConfig;
    private Path mcpConfigFile;
    private Path mcpCliConfigFile;
    private TerminalControl terminal;
    private volatile boolean devChannelWatchArmed; // one-shot: auto-confirm the dev-channel warning
    private org.eclipse.swt.widgets.List dirList;
    private org.eclipse.swt.widgets.List trackedList;
    private List<String> defaultMcpDirsToSeed;

    // Transcript tab — read-only view mined from Claude Code's own on-disk JSONL records.
    // It tails the append-only JSONL: a 1s timer reads only the bytes past transcriptOffset
    // and appends just the new entries, never re-navigating during normal operation.
    private DS_WebView2 transcriptWebView;
    private CTabItem transcriptTab;       // the Transcript tab, for the reveal-scroll listener
    private boolean transcriptRevealed;   // one-shot: snap to bottom the first time the tab is shown
    private Path ccCwd; // the cwd CC was launched in (used to locate its transcript folder)
    @DS_ORM protected boolean transcriptShowAll = false; // surface system/redacted/unknown lines
    private Path transcriptFile;     // cached once located (avoids re-scanning every tick)
    private long transcriptOffset;   // bytes of the JSONL already consumed/rendered
    private boolean transcriptPolling; // guards the self-rescheduling poll timer
    private boolean transcriptNoneShown; // "no transcript yet" note emitted once
    private static final long TRANSCRIPT_POLL_MS = 1000;

    // HR-style input area below the tabs; submits into the interactive terminal.
    private ChatInputAreaWithAttachments inputArea;
    private CTabFolder tabFolder;

    // Regular pickup of the input draft (mirrors japp ClaudeFrame's input backup):
    // focus-gated + change-gated periodic snapshot, so a crash/close never loses a draft.
    private static final int BACKUP_INTERVAL_MS = 10_000;
    private static final String INPUT_BACKUP_DIR = "data_runtime/cc_ui_input_backup";
    private String lastBackedUpText = "";
    private boolean backupTimerActive = false;
    // Monotonic per-frame counter so two backups in the same wall-clock second (the timestamp
    // format is second-resolution) get distinct filenames instead of overwriting each other.
    private int inputBackupSeq = 0;

    // "Thinking..." activity indicator above the input area, driven by terminal output.
    private Composite thinkingBar;
    private Label thinkingLabel;
    private boolean thinking;
    private long thinkingStartMs;
    private volatile long lastOutputMs;
    private volatile boolean outputArmed;
    private static final long THINKING_IDLE_MS = 1500;
    private static final long THINKING_TICK_MS = 500;

    // Submit timing: after writing the body, wait until terminal output has been
    // quiet for SUBMIT_QUIET_MS (body fully echoed/ingested) before sending the lone
    // CR, re-checking every SUBMIT_POLL_MS, with SUBMIT_MAX_WAIT_MS as a hard fallback.
    // Replaces the old fixed 40ms CR that raced the TUI and corrupted large messages.
    private static final long SUBMIT_QUIET_MS = 80;
    private static final int SUBMIT_POLL_MS = 20;
    private static final long SUBMIT_MAX_WAIT_MS = 1500;

    // Properties launch summary + the claude.ai bridge session discovered from the transcript.
    private org.eclipse.swt.widgets.Text infoText;
    private org.eclipse.swt.widgets.Text toolsText; // current allowed built-in tools (Properties)
    private org.eclipse.swt.widgets.Text channelInput; // Properties: app->CC channel push box
    private String propertiesInfo;
    private volatile String bridgeSessionId;
    private Thread bridgeWaiter;
    // Daemon worker that performs the off-UI-thread session open (I/O + process spawn).
    private Thread sessionOpenWorker;

    public ClaudeCodeUiFrame(Subapp owner) {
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
    public void setSystemPrompt(String systemPrompt) { this.systemPrompt = systemPrompt; }
    public void setInitialPrompt(String initialPrompt) { this.initialPrompt = initialPrompt; }
    public void setModel(String model) { this.model = model; }
    public void setPermissionMode(String permissionMode) { this.permissionMode = permissionMode; }
    public void setDebug(boolean debug) { this.debug = debug; }
    public void setSystemPromptMode(SystemPromptMode promptMode) { this.promptMode = promptMode; }
    public void setDefaultMcpDirsToSeed(List<String> dirs) { this.defaultMcpDirsToSeed = dirs; }
    public void setAllowedBuiltinTools(List<String> tools) { this.allowedTools = CcBuiltinTools.sanitize(tools); }
    public void setChannelEnabled(boolean channelEnabled) { this.channelEnabled = channelEnabled; }
    public boolean isChannelEnabled() { return channelEnabled; }

    @Override
    public String getTitle() {
        String name = chatName != null ? chatName : "Claude";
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

        Path wd = workingDirectory != null ? Path.of(workingDirectory) : getApp().getWorkingDirectory();
        ccCwd = wd;

        // The frame appears instantly with this placeholder. All the slow session-open work
        // — the HR-data-dir reads/writes and the ConPTY/CreateProcessW spawn — runs off the
        // SWT UI thread in startSessionOpen(), so the whole app stays responsive while a
        // session comes up. Previously this method did everything inline on the UI thread,
        // which froze the app for tens of seconds when the data dir was slow.
        Composite loading = new Composite(this, SWT.NONE);
        loading.setLayout(new GridLayout(1, false));
        loading.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        Label loadingLabel = new Label(loading, SWT.NONE);
        loadingLabel.setText("Starting session...");
        layout(true, true);

        startSessionOpen(wd, loading);
    }

    /**
     * Off-UI-thread session open: every blocking step (the HR-data-dir reads/writes and the
     * {@code CreateProcessW} spawn) runs on a daemon worker; the UI thread is touched only to
     * build the widget tree (cheap, ~160 ms). The launch command is resolved first, then we
     * hop to the UI thread to build widgets, then back off-thread to spawn the process.
     */
    private void startSessionOpen(Path wd, Composite loading) {
        final Path chatsDir = ((HeadlessRiderSubapp) getOwnerSubapp()).getChatsDir();
        sessionOpenWorker = new Thread(() -> {
            try {
                // ---- blocking I/O, off the UI thread ----
                // Resume iff the session file already exists (it is created together with the
                // first launch, so its presence on a later open means we launched before).
                long tHeader = System.currentTimeMillis();
                Path resolved = resolveSessionFile(chatsDir, frameUuid);
                final boolean resume;
                if (resolved != null && Files.exists(resolved)) {
                    sessionFile = resolved;
                    resume = true;
                    restoreFromHeader();
                } else {
                    sessionFile = createSessionFile(chatsDir);
                    resume = false;
                }
                log.debug("CC UI #{} header restore took {} ms", displayNumber,
                        System.currentTimeMillis() - tHeader);

                // MCP config — same scheme as HeadlessRiderFrame ({uuid}_mcp.json + {uuid}_cli_mcp.json).
                long tMcp = System.currentTimeMillis();
                mcpConfigFile = mcpConfigPathFromSession(sessionFile);
                mcpConfig = SessionMcpConfig.load(mcpConfigFile);

                if (defaultMcpDirsToSeed != null && !defaultMcpDirsToSeed.isEmpty() && mcpConfig.getDirs().isEmpty()) {
                    mcpConfig.getDirs().addAll(defaultMcpDirsToSeed);
                    mcpConfig.save(mcpConfigFile);
                }

                final String wdStr = wd.toString();
                if (!mcpConfig.getDirs().contains(wdStr)) {
                    mcpConfig.getDirs().add(0, wdStr);
                    mcpConfig.save(mcpConfigFile);
                }

                HeadlessRiderSubapp hrSubapp = (HeadlessRiderSubapp) getOwnerSubapp();
                hrSubapp.createSessionContext(frameUuid, wdStr, mcpConfig.getDirs());
                mcpCliConfigFile = writeMcpCliConfig(sessionFile, hrSubapp.getMcpPort(), frameUuid);
                log.debug("CC UI #{} mcp-config I/O took {} ms", displayNumber,
                        System.currentTimeMillis() - tMcp);

                long tCmd = System.currentTimeMillis();
                final String command = buildCommand(resume);
                log.debug("CC UI #{} buildCommand took {} ms", displayNumber,
                        System.currentTimeMillis() - tCmd);
                log.info("CC UI #{} launch: {}", displayNumber, command);

                // ---- build the widget tree on the UI thread (cheap) ----
                org.eclipse.swt.widgets.Display display = getDisplay();
                if (display == null || display.isDisposed()) return;
                display.syncExec(() -> {
                    if (isDisposed()) return;
                    loading.dispose();
                    buildSessionUi(command, resume, wd, wdStr);
                    layout(true, true);
                });

                // ---- spawn the process off the UI thread (CreateProcessW ~2 s) ----
                if (isDisposed() || terminal == null || terminal.isDisposed()) return;
                long tStart = System.currentTimeMillis();
                log.info("CC UI #{} executing: {}", displayNumber, command);
                terminal.start();
                log.debug("CC UI #{} terminal.start took {} ms", displayNumber,
                        System.currentTimeMillis() - tStart);

                // Record that this session's Claude id has been launched. Keeps the file at
                // >1 line so HeadlessRiderFrame (which resumes only when the file has more than
                // a header) will --resume this same session if opened with the HR runner.
                if (!resume) {
                    appendLaunchMarker();
                }

                // Wait (off the UI thread) for Claude Code to write its transcript + bridge-session line.
                if (!isDisposed()) {
                    startBridgeWaiter();
                }
            } catch (Throwable e) {
                log.error("CC UI #{} session open failed", displayNumber, e);
            }
        }, "cc-ui-open-" + displayNumber);
        sessionOpenWorker.setDaemon(true);
        sessionOpenWorker.start();
    }

    /**
     * Build the session's widget tree (UI thread). The data-dependent fields (header values,
     * mcpConfig dirs) and the launch {@code command} have already been resolved off-thread by
     * {@link #startSessionOpen}; this method only creates/wires SWT widgets and does not block.
     * The terminal control is created here but started later (off-thread) by the worker.
     */
    private void buildSessionUi(String command, boolean resume, Path wd, String wdStr) {
        // Toolbar — read-only labels (interactive flags are fixed at launch).
        Composite toolbar = new Composite(this, SWT.BORDER);
        toolbar.setLayout(new GridLayout(4, false));
        toolbar.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        Label nameLabel = new Label(toolbar, SWT.NONE);
        nameLabel.setText("#" + displayNumber + " " + (chatName != null ? chatName : "Claude"));

        Label wdLabel = new Label(toolbar, SWT.NONE);
        wdLabel.setText(wdStr);
        wdLabel.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        Label modelLabel = new Label(toolbar, SWT.NONE);
        modelLabel.setText(model);

        Label pmLabel = new Label(toolbar, SWT.NONE);
        pmLabel.setText(permissionMode);

        // Vertical sash: tabs on top, HR-style input area on the bottom.
        DS_SashForm sashForm = new DS_SashForm(this, SWT.VERTICAL);
        sashForm.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        // Tabs: live terminal + transcript + MCP-directory editor.
        tabFolder = new CTabFolder(sashForm, SWT.TOP);
        tabFolder.setSimple(true);

        CTabItem termTab = new CTabItem(tabFolder, SWT.NONE);
        termTab.setText("Terminal");
        // `command` and the launch flags were resolved off-thread in startSessionOpen().
        java.util.Map<String, String> envOverride = ((HeadlessRiderSubapp) getOwnerSubapp()).claudeEnvOverride();
        terminal = new TerminalControl(tabFolder, getApp(), command, wd, envOverride);
        terminal.setOnOutput(this::onTerminalOutput);
        termTab.setControl(terminal);
        if (channelEnabled) armDevChannelAutoConfirm();

        // Transcript tab — mined from Claude Code's own JSONL records, rendered with the same
        // WebView2 surface HeadlessRiderFrame uses for its Messages tab (shared HTML + JS API).
        transcriptTab = new CTabItem(tabFolder, SWT.NONE);
        transcriptTab.setText("Transcript");
        Composite transcriptPanel = new Composite(tabFolder, SWT.NONE);
        transcriptTab.setControl(transcriptPanel);
        GridLayout transcriptLayout = new GridLayout(1, false);
        transcriptLayout.marginWidth = 0;
        transcriptLayout.marginHeight = 0;
        transcriptLayout.verticalSpacing = 0;
        transcriptPanel.setLayout(transcriptLayout);

        Composite transcriptBar = new Composite(transcriptPanel, SWT.NONE);
        transcriptBar.setLayout(new GridLayout(4, false));
        transcriptBar.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, true, false));
        Button reloadButton = new Button(transcriptBar, SWT.PUSH);
        reloadButton.setText("Reload");
        reloadButton.addListener(SWT.Selection, e -> reloadTranscript());
        Button showAllButton = new Button(transcriptBar, SWT.CHECK);
        showAllButton.setText("Show all");
        showAllButton.setSelection(transcriptShowAll);
        showAllButton.addListener(SWT.Selection, e -> {
            transcriptShowAll = showAllButton.getSelection();
            saveCfg(); // persist the toggle via the frame's @DS_ORM suffix
            reloadTranscript(); // filter change rebuilds: it alters which historical lines show
        });
        Button collapseAllButton = new Button(transcriptBar, SWT.PUSH);
        collapseAllButton.setText("Collapse all CC messages");
        collapseAllButton.addListener(SWT.Selection, e -> execTranscript("collapseAll()"));
        Button expandAllButton = new Button(transcriptBar, SWT.PUSH);
        expandAllButton.setText("Expand all");
        expandAllButton.addListener(SWT.Selection, e -> execTranscript("expandAll()"));

        transcriptWebView = new DS_WebView2(transcriptPanel, SWT.NONE, null,
                getApp().getWorkingDirectory().resolve("data_runtime/webview2_userdata"));
        transcriptWebView.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        transcriptWebView.onReady(() -> {
            if (isDisposed() || transcriptWebView.isDisposed()) return;
            getDisplay().asyncExec(() -> {
                reloadTranscript();   // initial full populate
                startTranscriptPoll(); // then tail for runtime updates
            });
        });

        // The transcript is populated while this tab is hidden (zero-sized webview), so the
        // per-message sticky scroll resolves to the top. Snap to the bottom once, the first time
        // the tab is actually revealed and sized. asyncExec lets the tab's resize settle first;
        // requestAnimationFrame waits for the webview's post-resize relayout.
        tabFolder.addListener(SWT.Selection, e -> {
            if (!transcriptRevealed && tabFolder.getSelection() == transcriptTab) {
                transcriptRevealed = true;
                getDisplay().asyncExec(() -> execTranscript(
                        "requestAnimationFrame(function(){window.scrollTo(0,document.body.scrollHeight);})"));
            }
        });

        // Tracked files — a per-session convenience list of files the user keeps asking CC to
        // re-read. Double-click an entry to insert "re-read <path>" into the input box below;
        // single click only selects (for Remove). Same List + button-column idiom as the MCP
        // Directories editor in Properties.
        CTabItem trackedTab = new CTabItem(tabFolder, SWT.NONE);
        trackedTab.setText("Tracked files");
        Composite trackedPanel = new Composite(tabFolder, SWT.NONE);
        trackedTab.setControl(trackedPanel);
        GridLayout trackedLayout = new GridLayout(2, false);
        trackedLayout.marginWidth = 8;
        trackedLayout.marginHeight = 8;
        trackedPanel.setLayout(trackedLayout);

        trackedList = new org.eclipse.swt.widgets.List(trackedPanel,
                SWT.BORDER | SWT.V_SCROLL | SWT.MULTI);
        trackedList.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        trackedList.addListener(SWT.DefaultSelection, e -> insertReReadForSelection());

        Composite trackedButtons = new Composite(trackedPanel, SWT.NONE);
        trackedButtons.setLayout(new GridLayout(1, true));
        trackedButtons.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, false, false));

        Button addTrackedButton = new Button(trackedButtons, SWT.PUSH);
        addTrackedButton.setText("Add...");
        addTrackedButton.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        addTrackedButton.addListener(SWT.Selection, e -> {
            FileDialog fd = new FileDialog(getShell(), SWT.OPEN | SWT.MULTI);
            fd.setText("Add tracked files");
            if (fd.open() == null) return;
            String filterPath = fd.getFilterPath();
            for (String name : fd.getFileNames()) {
                String path = Path.of(filterPath, name).toString();
                if (!trackedFiles.contains(path)) {
                    trackedFiles.add(path);
                }
            }
            refreshTrackedList();
            saveTrackedFiles();
        });

        Button removeTrackedButton = new Button(trackedButtons, SWT.PUSH);
        removeTrackedButton.setText("Remove");
        removeTrackedButton.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        removeTrackedButton.addListener(SWT.Selection, e -> {
            int[] selection = trackedList.getSelectionIndices();
            if (selection.length == 0) return;
            for (int i = selection.length - 1; i >= 0; i--) {
                trackedFiles.remove(selection[i]);
                trackedList.remove(selection[i]);
            }
            saveTrackedFiles();
        });

        Button reReadTrackedButton = new Button(trackedButtons, SWT.PUSH);
        reReadTrackedButton.setText("Re-read selected");
        reReadTrackedButton.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        reReadTrackedButton.addListener(SWT.Selection, e -> insertReReadForSelection());

        refreshTrackedList();

        CTabItem propsTab = new CTabItem(tabFolder, SWT.NONE);
        propsTab.setText("Properties");
        Composite props = new Composite(tabFolder, SWT.NONE);
        propsTab.setControl(props);
        GridLayout propsLayout = new GridLayout(2, false);
        propsLayout.marginWidth = 8;
        propsLayout.marginHeight = 8;
        props.setLayout(propsLayout);

        Label detailsLabel = new Label(props, SWT.NONE);
        detailsLabel.setText("Launch details:");
        GridData detailsLabelData = new GridData(SWT.LEFT, SWT.TOP, false, false);
        detailsLabelData.horizontalSpan = 2;
        detailsLabel.setLayoutData(detailsLabelData);

        infoText = new org.eclipse.swt.widgets.Text(props,
                SWT.BORDER | SWT.MULTI | SWT.READ_ONLY | SWT.WRAP | SWT.V_SCROLL);
        GridData infoData = new GridData(SWT.FILL, SWT.TOP, true, false);
        infoData.horizontalSpan = 2;
        infoData.heightHint = 180;
        infoText.setLayoutData(infoData);
        propertiesInfo = buildPropertiesInfo(command, wdStr, resume);
        renderBridgeIdLine();

        // Model: editable for existing sessions; rewrites the header, picked up on next resume.
        Label propsModelLabel = new Label(props, SWT.NONE);
        propsModelLabel.setText("Model (effective after next resume):");
        propsModelLabel.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));

        Combo propsModelCombo = new Combo(props, SWT.DROP_DOWN | SWT.READ_ONLY);
        propsModelCombo.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));
        for (String m : HeadlessRiderFrame.MODELS) propsModelCombo.add(m);
        int propsModelIdx = java.util.Arrays.asList(HeadlessRiderFrame.MODELS).indexOf(model);
        if (propsModelIdx >= 0) propsModelCombo.select(propsModelIdx);
        else { propsModelCombo.add(model); propsModelCombo.select(propsModelCombo.getItemCount() - 1); }
        propsModelCombo.addListener(SWT.Selection, e -> {
            model = propsModelCombo.getText();
            updateHeaderModel(model);
        });

        // Allowed built-in tools: report + edit (effective after next resume).
        Label toolsLabel = new Label(props, SWT.NONE);
        toolsLabel.setText("Built-in tools:");
        GridData toolsLabelData = new GridData(SWT.LEFT, SWT.TOP, false, false);
        toolsLabelData.horizontalSpan = 2;
        toolsLabel.setLayoutData(toolsLabelData);

        toolsText = new org.eclipse.swt.widgets.Text(props,
                SWT.BORDER | SWT.MULTI | SWT.READ_ONLY | SWT.WRAP);
        GridData toolsData = new GridData(SWT.FILL, SWT.TOP, true, false);
        toolsData.heightHint = 40;
        toolsText.setLayoutData(toolsData);

        Button editToolsButton = new Button(props, SWT.PUSH);
        editToolsButton.setText("Edit Tools...");
        editToolsButton.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, false, false));
        editToolsButton.addListener(SWT.Selection, e -> {
            List<String> chosen = new BuiltinToolsDialog(getShell(), allowedTools).open();
            if (chosen != null) {
                allowedTools = CcBuiltinTools.sanitize(chosen);
                updateHeaderAllowedTools(allowedTools);
                renderToolsLine();
            }
        });
        renderToolsLine();

        // Channel on/off for this session — works for any session, new or existing.
        // Rewrites the header + cli mcp-config; effective after the next resume, since the
        // launch flag and mcp-config are read when CC starts.
        Button channelToggle = new Button(props, SWT.CHECK);
        channelToggle.setText("Enable channel (app->CC push; effective after next resume)");
        GridData channelToggleData = new GridData(SWT.LEFT, SWT.TOP, false, false);
        channelToggleData.horizontalSpan = 2;
        channelToggle.setLayoutData(channelToggleData);
        channelToggle.setSelection(channelEnabled);
        channelToggle.addListener(SWT.Selection, e -> {
            channelEnabled = channelToggle.getSelection();
            updateHeaderChannelEnabled(channelEnabled);
            HeadlessRiderSubapp hrSub = (HeadlessRiderSubapp) getOwnerSubapp();
            mcpCliConfigFile = writeMcpCliConfig(sessionFile, hrSub.getMcpPort(), frameUuid);
            if (channelInput != null && !channelInput.isDisposed()) {
                channelInput.setMessage(channelEnabled
                        ? "Type a message, press Send"
                        : "(enable the channel for this session first)");
            }
        });

        // Channel test hook: push a message into the running CC session (app -> CC).
        Label channelLabel = new Label(props, SWT.NONE);
        channelLabel.setText("Push to CC (channel):");
        GridData channelLabelData = new GridData(SWT.LEFT, SWT.TOP, false, false);
        channelLabelData.horizontalSpan = 2;
        channelLabel.setLayoutData(channelLabelData);

        channelInput = new org.eclipse.swt.widgets.Text(props, SWT.BORDER);
        channelInput.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        channelInput.setMessage(channelEnabled
                ? "Type a message, press Send"
                : "(enable the channel for this session first)");

        Button channelSend = new Button(props, SWT.PUSH);
        channelSend.setText("Send");
        channelSend.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, false, false));
        channelSend.addListener(SWT.Selection, e -> {
            String text = channelInput.getText().trim();
            if (text.isEmpty()) return;
            ((HeadlessRiderSubapp) getOwnerSubapp()).pushChannelMessage(frameUuid, text, java.util.Map.of());
            channelInput.setText("");
        });

        Label dirsLabel = new Label(props, SWT.NONE);
        dirsLabel.setText("MCP Directories:");
        GridData dirsLabelData = new GridData(SWT.LEFT, SWT.TOP, false, false);
        dirsLabelData.horizontalSpan = 2;
        dirsLabel.setLayoutData(dirsLabelData);

        dirList = new org.eclipse.swt.widgets.List(props, SWT.BORDER | SWT.V_SCROLL | SWT.MULTI);
        dirList.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        Composite dirButtons = new Composite(props, SWT.NONE);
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
                // Never remove the working directory (index 0).
                for (int i = selection.length - 1; i >= 0; i--) {
                    if (selection[i] > 0) {
                        dirList.remove(selection[i]);
                    }
                }
                saveMcpDirs();
                recreateSessionContext();
            }
        });

        // HR-style input area below the tabs. Submitting injects into the interactive
        // claude TUI with line breaks translated to Ctrl+J (see sendInputToTerminal).
        // Bottom panel: a hidden "Thinking..." bar above the input area, so the
        // SashForm still has exactly two children (tabFolder, bottomPanel).
        Composite bottomPanel = new Composite(sashForm, SWT.NONE);
        GridLayout bottomLayout = new GridLayout(1, false);
        bottomLayout.marginWidth = 0;
        bottomLayout.marginHeight = 0;
        bottomLayout.verticalSpacing = 0;
        bottomPanel.setLayout(bottomLayout);

        // Activity indicator — same lightweight toolbar idiom as the top toolbar.
        thinkingBar = new Composite(bottomPanel, SWT.BORDER);
        thinkingBar.setLayout(new GridLayout(1, false));
        thinkingBar.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        // Always present (never excluded/hidden) so it never shifts the input area;
        // only the label text changes between idle and "Thinking...".
        thinkingLabel = new Label(thinkingBar, SWT.NONE);
        // FILL width: the label is sized by the bar, not by its text — setText
        // alone never relayouts, so a text-sized label would stay one char wide.
        thinkingLabel.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        thinkingLabel.setText(" "); // reserve a constant one-line height when idle

        inputArea = new ChatInputAreaWithAttachments(bottomPanel, SWT.NONE, getApp());
        inputArea.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        inputArea.setSendListener(this::sendInputToTerminal);
        inputArea.setBlurbButtonListener(e -> showBlurbs());
        // Become the snippets target while the input has focus (same as HeadlessRiderFrame).
        inputArea.getInputText().addListener(SWT.FocusIn, e -> SnippetsFrame.registerSnippetTarget(this));
        // Regular pickup of the draft while the input is focused (same idiom as ClaudeFrame).
        inputArea.getInputText().addListener(SWT.FocusIn, e -> startBackupTimer());
        inputArea.getInputText().addListener(SWT.FocusOut, e -> stopBackupTimer());
        sashForm.setWeights(new int[]{4, 1});

        populateDirList();
        tabFolder.setSelection(0);

        // The header (chatName/workingDirectory) was restored off-thread after the framework
        // first routed this frame and read getTitle(), so refresh the tab title now.
        updateTabText();
    }

    private void appendLaunchMarker() {
        if (sessionFile == null) return;
        try {
            Files.writeString(sessionFile, "{\"type\":\"launched\"}\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            log.warn("Failed to append launch marker to {}", sessionFile, e);
        }
    }

    // =========================================================================
    // Bridge session (claude.ai remote-control web session)
    // =========================================================================

    /**
     * Poll (off the UI thread, up to {@link #BRIDGE_WAIT_TIMEOUT_MS}) for Claude Code's
     * transcript file and its {@code bridge-session} line. When found, hop to the UI thread
     * to show the bridge id and open the matching claude.ai web session.
     */
    private void startBridgeWaiter() {
        final Path cwd = ccCwd;
        final String sessionId = frameUuid;
        final Path claudeConfigDir = ((HeadlessRiderSubapp) getOwnerSubapp()).resolvedClaudeDataDir();
        bridgeWaiter = new Thread(() -> {
            long deadline = System.currentTimeMillis() + BRIDGE_WAIT_TIMEOUT_MS;
            String bridgeId = null;
            while (System.currentTimeMillis() < deadline && !Thread.currentThread().isInterrupted()) {
                Path file = CcTranscriptReader.locate(claudeConfigDir, cwd, sessionId);
                if (file != null) {
                    bridgeId = CcTranscriptReader.findBridgeSessionId(file);
                    if (bridgeId != null) break;
                }
                try {
                    Thread.sleep(BRIDGE_POLL_INTERVAL_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
            if (bridgeId == null) {
                log.info("CC UI #{}: no bridge-session id within {} ms", displayNumber, BRIDGE_WAIT_TIMEOUT_MS);
                return;
            }
            final String found = bridgeId;
            org.eclipse.swt.widgets.Display display = getDisplay();
            if (display == null || display.isDisposed()) return;
            display.asyncExec(() -> onBridgeSessionId(found));
        }, "cc-ui-bridge-waiter-" + displayNumber);
        bridgeWaiter.setDaemon(true);
        bridgeWaiter.start();
    }

    /** On the UI thread: record the bridge id, show it in Properties, open the web session. */
    private void onBridgeSessionId(String bridgeId) {
        if (isDisposed()) return;
        this.bridgeSessionId = bridgeId;
        renderBridgeIdLine();

        // Auto-open of the claude.ai web session ("Claude") frame disabled: the bridge id is still
        // recorded and shown in Properties, but the Claude frame no longer pops open automatically.
        // bridgeSessionId is "cse_<id>"; the claude.ai web session URL uses "session_<id>".
        // String suffix = bridgeId.startsWith("cse_") ? bridgeId.substring("cse_".length()) : bridgeId;
        // String url = "https://claude.ai/code/session_" + suffix;
        //
        // ClaudeSubapp claude = getApp().getSubapp(ClaudeSubapp.class);
        // if (claude == null) {
        //     log.warn("ClaudeSubapp not registered; cannot open {}", url);
        //     return;
        // }
        // log.info("CC UI #{}: opening claude web session {}", displayNumber, url);
        // claude.openAtUrl(url);
    }

    /** (Re)render the Properties launch summary with the current bridge id (or a waiting note). */
    private void renderBridgeIdLine() {
        if (infoText == null || infoText.isDisposed() || propertiesInfo == null) return;
        String val = bridgeSessionId != null ? bridgeSessionId : "(waiting...)";
        infoText.setText(propertiesInfo + "\nBridge id   : " + val);
    }

    /** (Re)render the Properties built-in-tools line with the current allowed set. */
    private void renderToolsLine() {
        if (toolsText == null || toolsText.isDisposed()) return;
        toolsText.setText(CcBuiltinTools.displayList(allowedTools) + "\n(effective after next resume)");
    }

    /**
     * Rewrite the session-file header (line 0) in place: parse it, apply {@code mutator},
     * write it back, preserving line 0's other fields and all subsequent marker lines.
     * Whether the edit is immediate or takes effect on the next resume depends on the field —
     * launch flags are read back by {@link #restoreFromHeader()} when CC starts; pure UI
     * state (e.g. trackedFiles) is live at once. {@code what} is a log label ("field -> value").
     */
    private void updateHeader(String what, Consumer<ObjectNode> mutator) {
        if (sessionFile == null) return;
        try {
            List<String> lines = Files.readAllLines(sessionFile, StandardCharsets.UTF_8);
            if (lines.isEmpty()) return;
            ObjectNode header = (ObjectNode) mapper.readTree(lines.get(0));
            mutator.accept(header);
            StringBuilder sb = new StringBuilder(mapper.writeValueAsString(header)).append('\n');
            for (int i = 1; i < lines.size(); i++) {
                sb.append(lines.get(i)).append('\n');
            }
            Files.writeString(sessionFile, sb.toString(), StandardCharsets.UTF_8);
            log.info("CC UI #{}: updated header: {}", displayNumber, what);
        } catch (Exception e) {
            log.error("Failed to update header ({}): {}", what, sessionFile, e);
        }
    }

    /** Effective after next resume, when {@link #restoreFromHeader()} reads it back. */
    private void updateHeaderAllowedTools(List<String> tools) {
        updateHeader("allowedTools -> " + tools,
                h -> h.set("allowedTools", mapper.valueToTree(CcBuiltinTools.sanitize(tools))));
    }

    /**
     * Sort the tracked files by path and mirror them into the list widget. The model is what gets
     * sorted, never the widget alone: Remove works by selection index against both, so the two must
     * stay in the same order.
     */
    private void refreshTrackedList() {
        trackedFiles.sort(ClaudeCodeUiFrame::comparePaths);
        if (trackedList == null || trackedList.isDisposed()) return;
        trackedList.removeAll();
        for (String path : trackedFiles) {
            trackedList.add(path);
        }
    }

    /**
     * Order two paths segment by segment rather than as flat strings. Comparing whole strings lets
     * the separator compete with ordinary characters — 0x5C sits above '-' (0x2D), so "proj-old"
     * would sort ahead of "proj". Comparing segments also keeps a directory's own files together,
     * ahead of anything in its subdirectories. Case-insensitive, these being Windows paths.
     */
    private static int comparePaths(String a, String b) {
        Path pa;
        Path pb;
        try {
            pa = Path.of(a);
            pb = Path.of(b);
        } catch (Exception e) {
            return a.compareToIgnoreCase(b);  // unparseable entry from a hand-edited header
        }

        String rootA = pa.getRoot() == null ? "" : pa.getRoot().toString();
        String rootB = pb.getRoot() == null ? "" : pb.getRoot().toString();
        int c = rootA.compareToIgnoreCase(rootB);
        if (c != 0) return c;

        int countA = pa.getNameCount();
        int countB = pb.getNameCount();
        for (int i = 0; i < Math.min(countA, countB); i++) {
            boolean fileA = i == countA - 1;
            boolean fileB = i == countB - 1;
            if (fileA != fileB) return fileA ? -1 : 1;  // this directory's files before its subdirs
            c = pa.getName(i).toString().compareToIgnoreCase(pb.getName(i).toString());
            if (c != 0) return c;
        }
        return Integer.compare(countA, countB);
    }

    /** Persist the tracked-files list (Tracked files tab). Pure UI state — effective at once. */
    private void saveTrackedFiles() {
        updateHeader("trackedFiles -> " + trackedFiles.size() + " file(s)",
                h -> h.set("trackedFiles", mapper.valueToTree(trackedFiles)));
    }

    /**
     * Takes effect on the next resume: the channel's mcp-config entry and the
     * {@code --dangerously-load-development-channels} launch flag are built when CC starts,
     * so a running session must be reopened to pick up the change.
     */
    private void updateHeaderChannelEnabled(boolean enabled) {
        updateHeader("channelEnabled -> " + enabled, h -> h.put("channelEnabled", enabled));
    }

    /** Effective after next resume, when {@link #restoreFromHeader()} builds the launch command. */
    private void updateHeaderModel(String model) {
        updateHeader("model -> " + model, h -> h.put("model", model));
    }

    // =========================================================================
    // Command construction
    // =========================================================================

    /**
     * Build the single Windows command line for the interactive {@code claude}.
     * Interactive mode drops the headless-only flags (--print, --output-format,
     * --verbose, --include-partial-messages, --permission-prompt-tool).
     */
    private String buildCommand(boolean resume) {
        StringBuilder cmd = new StringBuilder("claude");

        // --tools leads the command line, value quoted. Built-in tool surface is configurable
        // per session (see allowedTools); CcBuiltinTools sanitizes/falls back to a safe default.
        cmd.append(" --tools ").append(q(CcBuiltinTools.toolsFlag(allowedTools)));

        if (model != null && !model.isEmpty() && !"default".equals(model)) {
            cmd.append(" --model ").append(model);
        }
        if (permissionMode != null && !permissionMode.isEmpty() && !"default".equals(permissionMode)) {
            cmd.append(" --permission-mode ").append(permissionMode);
        }
        if (debug) {
            cmd.append(" --debug");
        }
        if (resume) {
            cmd.append(" --resume ").append(frameUuid);
        } else {
            cmd.append(" --session-id ").append(frameUuid);
        }
        if (mcpCliConfigFile != null) {
            cmd.append(" --mcp-config ").append(q(mcpCliConfigFile.toString()));
        }

        // Auto-approve the same built-in selection plus the hr-mcp bridge tools.
        cmd.append(" --allowed-tools ").append(q(CcBuiltinTools.allowedToolsFlag(allowedTools)));

        // Channel: register the hr-channel MCP server (added to the mcp-config) as a channel.
        // Custom channels aren't allowlisted, so the development flag is required.
        if (channelEnabled) {
            cmd.append(" --dangerously-load-development-channels server:hr-channel");
        }

        if (promptMode != SystemPromptMode.NONE
                && systemPrompt != null && !systemPrompt.trim().isEmpty()) {
            Path promptFile = sessionFile.resolveSibling(sessionFile.getFileName() + "_sysprompt.txt");
            if (!Files.exists(promptFile)) {
                try {
                    Files.writeString(promptFile, systemPrompt.trim(), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    log.error("Failed to write system prompt file: {}", promptFile, e);
                }
            }
            cmd.append(promptMode == SystemPromptMode.APPEND
                    ? " --append-system-prompt-file " : " --system-prompt-file ");
            cmd.append(q(promptFile.toString()));
        }

        // --strict-mcp-config must be the very last flag, right before the
        // positional initial query (only meaningful when an mcp-config is passed).
        if (mcpCliConfigFile != null) {
            cmd.append(" --strict-mcp-config");
        }

        // Initial prompt as the positional arg — only on first launch, so reopening
        // (--resume) doesn't re-send it. Note: best for single-line prompts.
        if (!resume && initialPrompt != null && !initialPrompt.trim().isEmpty()) {
            cmd.append(" ").append(q(initialPrompt.trim()));
        }

        return cmd.toString();
    }

    /** Quote an argument for CreateProcessW (double-quote, escaping embedded quotes). */
    private static String q(String s) {
        return "\"" + s.replace("\"", "\\\"") + "\"";
    }

    /**
     * One-shot auto-confirm for the "WARNING: Loading development channels" prompt that Claude
     * Code shows at startup when launched with {@code --dangerously-load-development-channels}
     * (only when the channel is enabled for this session). Scans terminal output; on detecting
     * the warning it sends Enter and disarms. Disarms instead if the user types first.
     */
    private void armDevChannelAutoConfirm() {
        final String warning = "Loading development channels";
        devChannelWatchArmed = true;
        terminal.setOnUserInput(() -> devChannelWatchArmed = false);
        // setOnOutput is single-slot: chain to the thinking-indicator driver
        // instead of replacing it (it stays the sole behavior once disarmed).
        terminal.setOnOutput(() -> {
            onTerminalOutput();
            if (!devChannelWatchArmed) return;
            if (terminal.getEngine().snapshotText().contains(warning)) {
                devChannelWatchArmed = false;
                terminal.getEngine().write("\r");
                log.info("CC UI #{}: auto-confirmed dev-channel warning", displayNumber);
            }
        });
    }

    /** Read-only launch summary for the Properties tab: command line, system prompt, etc. */
    private String buildPropertiesInfo(String command, String wdStr, boolean resume) {
        StringBuilder sb = new StringBuilder();
        sb.append("CC data dir : ")
                .append(((HeadlessRiderSubapp) getOwnerSubapp()).claudeDataDirLabel()).append('\n');
        sb.append("Working dir : ").append(wdStr).append('\n');
        sb.append("Session id  : ").append(frameUuid).append(resume ? "  (resume)" : "  (new)").append('\n');
        sb.append("Model       : ").append("default".equals(model)
                ? "default (Claude Code chooses)" : model).append('\n');
        sb.append("Permission  : ").append(permissionMode).append('\n');
        sb.append("Debug       : ").append(debug ? "on" : "off").append('\n');
        sb.append("Sys prompt  : ").append(describeMode(promptMode)).append('\n');
        sb.append('\n');
        sb.append("Command line:\n").append(command).append('\n');
        sb.append('\n');
        boolean hasText = systemPrompt != null && !systemPrompt.trim().isEmpty();
        if (promptMode == SystemPromptMode.NONE) {
            sb.append("System prompt: (not applied — Claude Code uses its own default)");
            if (hasText) sb.append("\n\nConfigured text (unused):\n").append(systemPrompt.trim());
        } else {
            sb.append("System prompt:\n").append(hasText ? systemPrompt.trim() : "(none)");
        }
        return sb.toString();
    }

    /** Human-readable description of how the custom system prompt is applied (Properties tab). */
    private static String describeMode(SystemPromptMode mode) {
        return switch (mode) {
            case NONE -> "none (Claude Code default)";
            case APPEND -> "append to Claude Code default";
            case REPLACE -> "replace Claude Code default";
        };
    }

    // =========================================================================
    // Session file (header only — no message tracking)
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

    private Path createSessionFile(Path chatsDir) {
        try {
            Files.createDirectories(chatsDir);
            String timestamp = LocalDateTime.now().format(Globals.FILENAME_TIMESTAMP_FORMAT);
            String fileUuid = frameUuid.replace('-', '_');
            Path file = chatsDir.resolve(timestamp + "_" + fileUuid + ".json");
            ObjectNode header = mapper.createObjectNode()
                    .put("sessionId", frameUuid)
                    .put("chatName", chatName)
                    .put("workingDirectory", workingDirectory)
                    .put("createdAt", LocalDateTime.now().format(Globals.TIMESTAMP_FORMAT))
                    .put("kind", SessionKind.CC_UI.key);
            if (systemPrompt != null) header.put("systemPrompt", systemPrompt);
            if (initialPrompt != null) header.put("initialPrompt", initialPrompt);
            if (model != null) header.put("model", model);
            if (permissionMode != null) header.put("permissionMode", permissionMode);
            header.put("debug", debug);
            header.put("systemPromptMode", promptMode.name());
            header.set("allowedTools", mapper.valueToTree(CcBuiltinTools.sanitize(allowedTools)));
            header.put("channelEnabled", channelEnabled);
            header.set("trackedFiles", mapper.valueToTree(trackedFiles));
            Files.writeString(file, mapper.writeValueAsString(header) + "\n", StandardCharsets.UTF_8);
            log.info("Created CC UI session file: {}", file);
            return file;
        } catch (Exception e) {
            log.error("Failed to create CC UI session file", e);
            return null;
        }
    }

    private void restoreFromHeader() {
        try {
            List<String> lines = Files.readAllLines(sessionFile, StandardCharsets.UTF_8);
            if (lines.isEmpty()) return;
            JsonNode h = mapper.readTree(lines.get(0));
            if (chatName == null) chatName = h.path("chatName").asText(null);
            if (workingDirectory == null) workingDirectory = h.path("workingDirectory").asText(null);
            if (systemPrompt == null) systemPrompt = h.path("systemPrompt").asText(null);
            if (initialPrompt == null) initialPrompt = h.path("initialPrompt").asText(null);
            String m = h.path("model").asText(null);
            if (m != null) model = m;
            String pm = h.path("permissionMode").asText(null);
            if (pm != null) permissionMode = pm;
            debug = h.path("debug").asBoolean(debug);
            if (h.has("systemPromptMode")) {
                try {
                    promptMode = SystemPromptMode.valueOf(h.path("systemPromptMode").asText());
                } catch (IllegalArgumentException ignored) { /* unknown value -> keep default */ }
            } else if (systemPrompt != null && !systemPrompt.trim().isEmpty()) {
                // Old header: only the appendSystemPrompt boolean was stored.
                promptMode = SystemPromptMode.fromLegacyAppend(h.path("appendSystemPrompt").asBoolean(false));
            } else {
                promptMode = SystemPromptMode.NONE;
            }
            channelEnabled = h.path("channelEnabled").asBoolean(channelEnabled);
            JsonNode toolsNode = h.path("allowedTools");
            if (toolsNode.isArray()) {
                List<String> tools = new ArrayList<>();
                for (JsonNode t : toolsNode) tools.add(t.asText());
                allowedTools = CcBuiltinTools.sanitize(tools);
            }
            JsonNode trackedNode = h.path("trackedFiles");
            if (trackedNode.isArray()) {
                List<String> tracked = new ArrayList<>();
                for (JsonNode t : trackedNode) tracked.add(t.asText());
                tracked.sort(ClaudeCodeUiFrame::comparePaths);
                trackedFiles = tracked;
            }
        } catch (Exception e) {
            log.error("Failed to read CC UI session header: {}", sessionFile, e);
        }
    }

    // =========================================================================
    // MCP config (per-session sandbox; same wiring as HeadlessRiderFrame)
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

    private void populateDirList() {
        if (dirList == null || dirList.isDisposed()) return;
        dirList.removeAll();
        for (String dir : mcpConfig.getDirs()) {
            dirList.add(dir);
        }
    }

    private void recreateSessionContext() {
        HeadlessRiderSubapp hrSubapp = (HeadlessRiderSubapp) getOwnerSubapp();
        String wdStr = workingDirectory != null ? workingDirectory : getApp().getWorkingDirectory().toString();
        hrSubapp.createSessionContext(frameUuid, wdStr, mcpConfig.getDirs());
    }

    private Path mcpConfigPathFromSession(Path sessionFilePath) {
        if (sessionFilePath == null) return null;
        String name = sessionFilePath.getFileName().toString();
        String mcpName = name.replaceFirst("\\.json$", "_mcp.json");
        return sessionFilePath.getParent().resolve(mcpName);
    }

    private Path writeMcpCliConfig(Path sessionFilePath, int port, String uuid) {
        if (sessionFilePath == null) return null;
        try {
            String name = sessionFilePath.getFileName().toString();
            String cliName = name.replaceFirst("\\.json$", "_cli_mcp.json");
            Path file = sessionFilePath.getParent().resolve(cliName);
            ObjectNode mcpServers = mapper.createObjectNode();
            String url = "http://localhost:" + port + "/" + uuid + "/mcp";
            mcpServers.set("hr-mcp", mapper.createObjectNode().put("type", "http").put("url", url));
            if (channelEnabled) {
                mcpServers.set("hr-channel", channelServerConfig(port, uuid));
            }
            ObjectNode root = mapper.createObjectNode();
            root.set("mcpServers", mcpServers);
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);
            Files.writeString(file, json, StandardCharsets.UTF_8);
            log.debug("Wrote CLI MCP config: {}", file);
            return file;
        } catch (Exception e) {
            log.error("Failed to write CLI MCP config", e);
            return null;
        }
    }

    /**
     * Build the stdio mcp-config entry for the {@code hr-channel} server: a fresh JVM
     * running {@link com.sodol.headless_rider.channel.ChannelMcpServerMain}, reusing this
     * app's java executable and classpath so it loads the same compiled classes. The
     * channel server polls {@code http://localhost:<port>/<uuid>/channel} for app pushes.
     */
    private ObjectNode channelServerConfig(int port, String uuid) {
        String javaExe = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");
        String wdStr = workingDirectory != null ? workingDirectory : getApp().getWorkingDirectory().toString();

        ObjectNode entry = mapper.createObjectNode();
        entry.put("command", javaExe);
        var argsArr = entry.putArray("args");
        argsArr.add("--enable-native-access=ALL-UNNAMED");
        argsArr.add("-cp");
        argsArr.add(classpath);
        argsArr.add("com.sodol.headless_rider.channel.ChannelMcpServerMain");
        argsArr.add("--session-id");
        argsArr.add(uuid);
        argsArr.add("--app-url");
        argsArr.add("http://localhost:" + port);
        argsArr.add("--wd");
        argsArr.add(wdStr);
        return entry;
    }

    // =========================================================================
    // Transcript (mined from Claude Code's on-disk JSONL records)
    // =========================================================================

    /**
     * Full rebuild: re-navigate to a fresh messages page (clearing the DOM), reset the read
     * cursor, then populate from byte 0. Used only for explicit/user actions — initial load,
     * the "Show all" toggle, a font change, and the manual Reload button — never for routine
     * runtime updates (those append incrementally via {@link #consumeNewLines}).
     */
    private void reloadTranscript() {
        if (transcriptWebView == null || transcriptWebView.isDisposed()) return;
        transcriptWebView.navigateToString(HeadlessRiderFrame.buildMessagesHtml(getApp()), () -> {
            if (isDisposed() || transcriptWebView.isDisposed()) return;
            transcriptFile = null;
            transcriptOffset = 0;
            transcriptNoneShown = false;
            consumeNewLines();
        });
    }

    /**
     * Tail the JSONL: read only the bytes appended since {@link #transcriptOffset} and append
     * the resulting entries to the existing DOM (no re-navigation). The cheap idle path is a
     * single {@code Files.size()} compare. Called by the poll timer and right after a reload.
     */
    private void consumeNewLines() {
        if (transcriptWebView == null || transcriptWebView.isDisposed()) return;

        if (transcriptFile == null) {
            transcriptFile = CcTranscriptReader.locate(
                    ((HeadlessRiderSubapp) getOwnerSubapp()).resolvedClaudeDataDir(), ccCwd, frameUuid);
            if (transcriptFile == null) {
                if (!transcriptNoneShown) {
                    transcriptNoneShown = true;
                    execTranscript("addMsg('', 'role-assistant', " + HeadlessRiderFrame.toJs(
                            "No transcript found yet for session " + frameUuid
                                    + ".\nSend a message in the Terminal tab to begin.") + ")");
                }
                return;
            }
        }

        try {
            long size = Files.size(transcriptFile);
            if (size == transcriptOffset) return;            // nothing new
            if (size < transcriptOffset) { reloadTranscript(); return; } // replaced/rotated

            CcTranscriptReader.Tail tail =
                    CcTranscriptReader.parseFrom(transcriptFile, transcriptOffset, transcriptShowAll);
            renderEntries(tail.entries());
            transcriptOffset = tail.nextOffset();
        } catch (IOException e) {
            log.warn("Failed to read transcript {}", transcriptFile, e);
            execTranscript("addMsg('Error:', 'role-error', "
                    + HeadlessRiderFrame.toJs("Failed to read transcript: " + e.getMessage()) + ")");
        }
    }

    /** Append a batch of mined entries to the WebView via the shared message JS API. */
    private void renderEntries(List<CcTranscriptReader.Entry> entries) {
        for (CcTranscriptReader.Entry en : entries) {
            String ts = HeadlessRiderFrame.toJs(en.meta());  // footer metadata line, or null
            switch (en.kind()) {
                case USER -> execTranscript("addMsg('You:', 'role-user', "
                        + HeadlessRiderFrame.toJs(en.text()) + ", false, " + ts + ")");
                case ASSISTANT -> execTranscript("addMsgHtml('Claude:', 'role-assistant', "
                        + HeadlessRiderFrame.toJs(HeadlessRiderFrame.renderMarkdown(en.text())) + ", false, " + ts + ")");
                case THINKING -> execTranscript("addMsg('Thinking:', 'role-assistant', "
                        + HeadlessRiderFrame.toJs(en.text()) + ", false, " + ts + ")");
                case TOOL_USE -> execTranscript("addToolUse("
                        + HeadlessRiderFrame.toJs(en.toolName()) + ","
                        + HeadlessRiderFrame.toJs(en.text()) + ","
                        + HeadlessRiderFrame.toJs(en.toolId()) + "," + ts + ")");
                case TOOL_RESULT -> execTranscript("addToolResult("
                        + HeadlessRiderFrame.toJs(en.toolId()) + ","
                        + HeadlessRiderFrame.toJs(en.text()) + "," + en.isError() + "," + ts + ")");
                case SUMMARY -> execTranscript("addMsg('Summary:', 'role-assistant', "
                        + HeadlessRiderFrame.toJs(en.text()) + ", true, " + ts + ")");
                case SYSTEM -> execTranscript("addMsg('System:', 'role-tool', "
                        + HeadlessRiderFrame.toJs(en.text()) + ", true, " + ts + ")");
                case CHANNEL -> execTranscript("addMsg("
                        + HeadlessRiderFrame.toJs("Channel (" + en.toolName() + "):") + ", 'role-tool', "
                        + HeadlessRiderFrame.toJs(en.text()) + ", false, " + ts + ")");
            }
        }
    }

    /**
     * Start the self-rescheduling tail timer. Each tick appends any newly-written lines, then
     * re-arms while the frame and webview are alive. Stopped by {@link #handleCloseRequest}.
     */
    private void startTranscriptPoll() {
        if (transcriptPolling) return;
        transcriptPolling = true;
        scheduleTranscriptTick();
    }

    private void scheduleTranscriptTick() {
        if (!transcriptPolling || isDisposed()) return;
        org.eclipse.swt.widgets.Display display = getDisplay();
        if (display == null || display.isDisposed()) return;
        display.timerExec((int) TRANSCRIPT_POLL_MS, () -> {
            if (!transcriptPolling || isDisposed()) return;
            consumeNewLines();
            scheduleTranscriptTick();
        });
    }

    private void execTranscript(String script) {
        if (transcriptWebView != null && !transcriptWebView.isDisposed()) {
            transcriptWebView.executeScript(script, null);
        }
    }

    // =========================================================================
    // Input area -> interactive terminal
    // =========================================================================

    /**
     * Inject the input area's text into the interactive claude TUI. Line breaks are written
     * as Ctrl+J (LF, 0x0A) — which the TUI inserts as a newline — and a single trailing CR
     * (0x0D) submits. Without the translation, the first line break would submit the prompt.
     */
    private void sendInputToTerminal() {
        String text = inputArea.getText();
        List<Path> files = inputArea.getAttachedFiles();
        if ((text == null || text.trim().isEmpty()) && files.isEmpty()) return;

        // Persist the message FIRST — before any guard, before clearAndFocus(), before the
        // terminal write/submit can race or fail. A send from the input box must be recorded
        // (logged + backed up) no matter what happens next, so it can never be silently lost.
        // The full attachment file bodies are not logged/backed up — they can be large and are
        // already on disk; we capture the typed text, which is what would otherwise vanish.
        String typed = (text == null) ? "" : text;
        log.info("CC UI #{} send ({} attachment(s)): {}", displayNumber, files.size(), typed);
        if (!typed.isBlank()) {
            saveInputBackup(typed);
        }

        // Terminal must be alive to deliver. If not, the message is already logged+backed up
        // above; leave it in the input box (do NOT clear) so the user can retry.
        if (terminal == null || terminal.isDisposed() || !terminal.isRunning()) {
            log.warn("CC UI #{}: terminal not running — message backed up but NOT delivered", displayNumber);
            return;
        }

        // Combine attachments (file contents) then typed text, mirroring HeadlessRiderFrame.
        StringBuilder prompt = new StringBuilder();
        for (Path file : files) {
            try {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                if (!prompt.isEmpty()) prompt.append("\n\n");
                prompt.append("File: ").append(file.getFileName()).append("\n\n").append(content);
            } catch (IOException e) {
                log.error("Failed to read attached file: {}", file, e);
            }
        }
        if (text != null && !text.trim().isEmpty()) {
            if (!prompt.isEmpty()) prompt.append("\n\n");
            prompt.append(text);
        }
        if (prompt.isEmpty()) return;

        inputArea.clearAndFocus();
        // Reveal the Terminal on send — but not when the user is reading the Transcript.
        if (tabFolder != null && !tabFolder.isDisposed()
                && tabFolder.getSelection() != transcriptTab) {
            tabFolder.setSelection(0);
        }
        startThinking(); // show the activity indicator immediately on send

        // CR/LF -> Ctrl+J (newline-insert); a single trailing CR submits.
        String body = prompt.toString().replace("\r\n", "\n").replace('\r', '\n');
        while (body.endsWith("\n")) body = body.substring(0, body.length() - 1);
        var engine = terminal.getEngine();
        // Deliver as a bracketed paste when the TUI has enabled mode 2004 (DECSET
        // 2004): the whole body is ingested atomically, so a fast bulk write can't
        // outrun the TUI's input handling and drop characters on large messages.
        // ESC is the octal escape \033 to dodge the unicode-escape write hazard.
        if (engine.getBuffer().isBracketedPaste()) {
            engine.write("\033[200~" + body + "\033[201~");
        } else {
            engine.write(body);
        }
        // Submit with a lone CR, but NOT on a fixed timer: a large/multi-line body takes
        // longer than any fixed gap for the TUI to ingest, so a too-early CR submitted a
        // truncated message and left the tail as residue for the next send (and a CR that
        // coalesced into the body's PTY read was absorbed as a soft newline, submitting
        // nothing). Instead, wait until terminal output has been quiet for SUBMIT_QUIET_MS
        // (body fully echoed/ingested) before sending the CR, with a hard timeout fallback.
        // This makes the CR arrive as its own PTY read after the whole body — reliable submit.
        scheduleSubmitCr(System.currentTimeMillis() + SUBMIT_MAX_WAIT_MS);
    }

    /**
     * Self-rescheduling submit: write the lone CR once terminal output has settled (the
     * body is fully ingested) or the deadline passes. {@link #lastOutputMs} is updated by
     * {@link #onTerminalOutput}; the body's own echo keeps it fresh until ingestion ends.
     */
    private void scheduleSubmitCr(long deadline) {
        if (terminal == null || terminal.isDisposed() || !terminal.isRunning()) return;
        long now = System.currentTimeMillis();
        if (now - lastOutputMs >= SUBMIT_QUIET_MS || now >= deadline) {
            terminal.getEngine().write("\r");
            return;
        }
        getDisplay().timerExec(SUBMIT_POLL_MS, () -> scheduleSubmitCr(deadline));
    }

    // =========================================================================
    // "Thinking..." activity indicator (driven by terminal output)
    // =========================================================================

    /** Engine reader thread: record output time and arm a one-shot UI start. */
    private void onTerminalOutput() {
        lastOutputMs = System.currentTimeMillis();
        if (outputArmed) return;
        outputArmed = true;
        if (getDisplay() != null && !getDisplay().isDisposed()) {
            getDisplay().asyncExec(this::startThinking);
        }
    }

    private void startThinking() {
        if (isDisposed() || thinkingBar == null || thinkingBar.isDisposed()) return;
        long now = System.currentTimeMillis();
        lastOutputMs = now;
        if (thinking) return;
        thinking = true;
        thinkingStartMs = now;
        thinkingLabel.setText("Thinking...");
        getDisplay().timerExec((int) THINKING_TICK_MS, this::thinkingTick);
    }

    private void thinkingTick() {
        if (isDisposed() || !thinking) return;
        long now = System.currentTimeMillis();
        if (now - lastOutputMs > THINKING_IDLE_MS) {
            stopThinking();
            return;
        }
        long secs = (now - thinkingStartMs) / 1000;
        thinkingLabel.setText("Thinking... " + secs + "s");
        getDisplay().timerExec((int) THINKING_TICK_MS, this::thinkingTick);
    }

    private void stopThinking() {
        thinking = false;
        outputArmed = false;
        if (isDisposed() || thinkingLabel == null || thinkingLabel.isDisposed()) return;
        thinkingLabel.setText(" "); // blank but keeps the bar's fixed slot in place
    }

    // =========================================================================
    // Input draft backup (regular pickup of input area contents)
    // =========================================================================
    // Mirrors japp ClaudeFrame: a focus-gated, change-gated periodic snapshot of the
    // input draft to data_runtime/cc_ui_input_backup/<timestamp>.txt, so a crash or
    // close never loses typed-but-unsent text.

    private void startBackupTimer() {
        if (backupTimerActive) return;
        backupTimerActive = true;
        scheduleBackupCheck();
        log.trace("CC UI #{} input backup timer started", displayNumber);
    }

    private void stopBackupTimer() {
        backupTimerActive = false;
        log.trace("CC UI #{} input backup timer stopped", displayNumber);
    }

    private void scheduleBackupCheck() {
        if (!backupTimerActive || isDisposed()) return;
        getDisplay().timerExec(BACKUP_INTERVAL_MS, this::checkAndBackupInput);
    }

    private void checkAndBackupInput() {
        if (!backupTimerActive || isDisposed() || inputArea == null || inputArea.isDisposed()) {
            return;
        }
        String currentText = inputArea.getText();
        if (currentText != null && !currentText.isEmpty() && !currentText.equals(lastBackedUpText)) {
            saveInputBackup(currentText);
            lastBackedUpText = currentText;
        }
        scheduleBackupCheck();
    }

    private void saveInputBackup(String text) {
        try {
            Path backupDir = getApp().getWorkingDirectory().resolve(INPUT_BACKUP_DIR);
            Files.createDirectories(backupDir);
            String timestamp = LocalDateTime.now().format(Globals.FILENAME_TIMESTAMP_FORMAT);
            // Unique within a run and across concurrent frames: second-resolution timestamp
            // alone collides, so disambiguate with the frame id + a monotonic counter.
            Path backupFile = backupDir.resolve(timestamp + "_d" + displayNumber + "_" + (++inputBackupSeq) + ".txt");
            Files.writeString(backupFile, text, StandardCharsets.UTF_8);
            log.trace("CC UI #{} input backed up to {}", displayNumber, backupFile.getFileName());
        } catch (IOException e) {
            log.warn("CC UI #{} failed to backup input: {}", displayNumber, e.getMessage());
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

    /** Insert a re-read line for every selected tracked file. Shared by double-click and the button. */
    private void insertReReadForSelection() {
        for (String path : trackedList.getSelection()) {
            insertReReadLine(path);
        }
    }

    /**
     * Insert {@code re-read <path>} into the input box as its own line: if the caret sits
     * mid-line, break first so the directive never fuses with already-typed text.
     */
    private void insertReReadLine(String path) {
        if (inputArea == null || inputArea.isDisposed()) return;
        org.eclipse.swt.widgets.Text text = inputArea.getInputText();
        int caret = text.getCaretPosition();
        boolean atLineStart = caret == 0 || text.getText().charAt(caret - 1) == '\n';
        inputArea.insertAtCaret((atLineStart ? "" : "\n") + "re-read " + path + "\n");
    }

    /** Same blurb picker as HeadlessRiderFrame, against the shared blurb store. */
    private void showBlurbs() {
        String selectedText = inputArea.getInputText().getSelectionText();
        if (selectedText != null && !selectedText.isEmpty()) {
            BlurbStore store = new BlurbStore(getApp(), BLURBS_FILE);
            List<Blurb> blurbs = new ArrayList<>(store.load());
            blurbs.add(new Blurb(selectedText));
            store.save(blurbs);
        }
        org.eclipse.swt.graphics.Point buttonLoc = inputArea.getBlurbButton().toDisplay(0, 0);
        BlurbDialog dialog = new BlurbDialog(getShell(), buttonLoc, getApp(), BLURBS_FILE);
        String content = dialog.open();
        if (content != null) {
            inputArea.insertAtCaret(content);
        }
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    @Override
    public void onFrameStateChanged(FrameStateTransition t) {
        if (t.becameVisible() && terminal != null && !terminal.isDisposed()) {
            terminal.focusTerminal();
        }
        if (t.becameHidden() && SnippetsFrame.getSnippetTarget() == this) {
            SnippetsFrame.registerSnippetTarget(null);
        }
    }

    @Override
    public void onAppConfigChanged() {
        if (terminal != null && !terminal.isDisposed()) {
            terminal.onAppConfigChanged();
        }
        // Font change needs a full rebuild (the page CSS is baked into the HTML template).
        if (transcriptWebView != null && !transcriptWebView.isDisposed()) {
            reloadTranscript();
        }
    }

    @Override
    public void handleCloseRequest() {
        log.debug("CC UI frame #{} close requested", displayNumber);
        transcriptPolling = false; // stop the tail timer
        stopBackupTimer();         // stop the input-draft pickup timer
        if (sessionOpenWorker != null) {
            sessionOpenWorker.interrupt(); // best-effort cancel of an in-flight open
        }
        if (bridgeWaiter != null) {
            bridgeWaiter.interrupt();
        }
        if (terminal != null) {
            terminal.setOnOutput(null);
            terminal.stop();
        }
        if (getDisplay() != null && !getDisplay().isDisposed()) {
            getDisplay().timerExec(-1, this::thinkingTick); // cancel any pending tick
        }
        super.handleCloseRequest();
    }
}
