package com.sodol.japp.subapps.codex_ui;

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
import com.sodol.japp.shared.PathOrder;
import com.sodol.japp.subapps.default_subapp.snippets.SnippetsFrame;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader;
import com.sodol.japp.subapps.headless_rider.ChatInputAreaWithAttachments;
import com.sodol.japp.subapps.headless_rider.SessionMcpConfig;
import com.sodol.japp.subapps.headless_rider.TranscriptView;
import com.sodol.japp.subapps.terminal.TerminalControl;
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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * A session frame that runs OpenAI Codex CLI <em>interactively</em> in a real terminal
 * (Windows ConPTY) — the native Codex TUI embedded in the shell, with HeadlessRider's
 * project-management surface around it (working directory, per-session MCP sandbox dirs,
 * chat DB / session list, per-project defaults, HR-style input area, tracked files, and a
 * Transcript tab mined from Codex's own on-disk rollout).
 *
 * <p>Sibling of the Claude Code UI frame, with the Claude-only features removed (channel,
 * built-in tool allowlist, system prompt modes, bridge session, debug flag) and Codex's own
 * launch knobs added (sandbox, approval policy, reasoning effort).</p>
 *
 * <p>The one structural difference: Codex does not accept a caller-chosen session id. The
 * frame's {@code frameUuid} keys the chat DB and the MCP context; the id Codex assigns is
 * discovered after launch by watching the sessions folder for the new rollout and stored in
 * the session header as {@code codexSessionId}. Reopening runs {@code codex resume <id>}.</p>
 */
public class CodexUiFrame extends ContentFrame implements DS_SingleRowCfg {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper mapper = new ObjectMapper();

    private static final String BLURBS_FILE = "hr_blurbs.json"; // shared with the HR frames

    // "default" means: pass no -m flag, let Codex's own config choose. The dialog's model
    // combo is editable, so this list is only a starting point.
    static final String DEFAULT_MODEL = "default";
    static final String[] MODELS = {DEFAULT_MODEL, "gpt-5-codex", "gpt-5"};
    // "default" means: pass no model_reasoning_effort override.
    static final String[] REASONING_EFFORTS = {"default", "low", "medium", "high", "xhigh"};
    // codex --sandbox values; first is the default. read-only by default: file changes are
    // meant to go through the hr-mcp tools, and the OS sandbox then blocks any built-in
    // write path that survives (apply_patch has no config switch of its own).
    static final String[] SANDBOXES = {"read-only", "workspace-write", "danger-full-access"};
    // codex --ask-for-approval values; first is the default.
    static final String[] APPROVALS = {"on-request", "untrusted", "never"};

    // How long to wait for Codex to write its rollout after launch (its first line appears
    // within a few seconds; the wait is generous for a slow disk / first-run auth prompt).
    private static final long SESSION_ID_WAIT_TIMEOUT_MS = 120_000;
    private static final long SESSION_ID_POLL_INTERVAL_MS = 500;

    // Persisted via the base ContentFrame @DS_ORM suffix mechanism (restore-by-uuid).
    @DS_ORM protected String frameUuid;
    @DS_ORM protected int displayNumber;
    @DS_ORM protected String chatName;
    @DS_ORM protected String workingDirectory;
    @DS_ORM protected boolean transcriptShowAll = false; // surface context/turn/system lines

    // Launch configuration — restored from the session-file header, not @DS_ORM.
    private String initialPrompt;
    private String model = DEFAULT_MODEL;
    private String reasoningEffort = REASONING_EFFORTS[0];
    private String sandbox = SANDBOXES[0];
    private String approval = APPROVALS[0];
    // Drop Codex's built-in shell tools (features.shell_tool / features.unified_exec) so the
    // model works through the hr-mcp tools only. Default on; header field; next-resume.
    private boolean disableShellTools = true;
    // Per-session "tracked files" (Tracked files tab). Pure UI state, live at once.
    private List<String> trackedFiles = new ArrayList<>();
    // The session id Codex assigned (learned after the first launch); null until discovered.
    private volatile String codexSessionId;

    private Path sessionFile;
    private SessionMcpConfig mcpConfig;
    private Path mcpConfigFile;
    private TerminalControl terminal;
    private org.eclipse.swt.widgets.List dirList;
    private org.eclipse.swt.widgets.List trackedList;
    private List<String> defaultMcpDirsToSeed;

    // Transcript tab — the shared TranscriptView tails Codex's rollout; this frame supplies
    // only where the rollout is (needs codexSessionId) and how to parse it.
    private TranscriptView transcriptView;
    private CTabItem transcriptTab;
    private Path codexCwd; // the cwd Codex was launched in (matched against session_meta.cwd)

    // HR-style input area below the tabs; submits into the interactive terminal.
    private ChatInputAreaWithAttachments inputArea;
    private CTabFolder tabFolder;

    // Regular pickup of the input draft (focus-gated + change-gated periodic snapshot).
    private static final int BACKUP_INTERVAL_MS = 10_000;
    private static final String INPUT_BACKUP_DIR = "data_runtime/codex_ui_input_backup";
    private String lastBackedUpText = "";
    private boolean backupTimerActive = false;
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

    // Submit timing: after writing the body, wait until terminal output has been quiet for
    // SUBMIT_QUIET_MS, and never less than SUBMIT_MIN_DELAY_MS after the write, before
    // sending the lone CR (see sendInputToTerminal). The Codex TUI has paste-burst
    // detection: an Enter arriving within ~120 ms of fast input is inserted as a newline
    // instead of submitting, so the CR must stay clear of that window.
    private static final long SUBMIT_QUIET_MS = 250;
    private static final long SUBMIT_MIN_DELAY_MS = 300;
    private static final int SUBMIT_POLL_MS = 20;
    private static final long SUBMIT_MAX_WAIT_MS = 2500;
    private long submitBodyWrittenMs;

    // Properties launch summary.
    private org.eclipse.swt.widgets.Text infoText;
    private String propertiesInfo;
    private Thread sessionIdWaiter;
    // Daemon worker that performs the off-UI-thread session open (I/O + process spawn).
    private Thread sessionOpenWorker;

    public CodexUiFrame(Subapp owner) {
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
    public String getCodexSessionId() { return codexSessionId; }
    public void setInitialPrompt(String initialPrompt) { this.initialPrompt = initialPrompt; }
    public void setModel(String model) { this.model = model; }
    public void setReasoningEffort(String reasoningEffort) { this.reasoningEffort = reasoningEffort; }
    public void setSandbox(String sandbox) { this.sandbox = sandbox; }
    public void setApproval(String approval) { this.approval = approval; }
    public void setDisableShellTools(boolean disableShellTools) { this.disableShellTools = disableShellTools; }
    public void setDefaultMcpDirsToSeed(List<String> dirs) { this.defaultMcpDirsToSeed = dirs; }

    private CodexUiSubapp subapp() {
        return (CodexUiSubapp) getOwnerSubapp();
    }

    @Override
    public String getTitle() {
        String name = chatName != null ? chatName : "Codex";
        String proj = projectName();
        return proj.isEmpty() ? ("[CX] #" + displayNumber + " " + name) : ("[CX] " + proj + " #" + displayNumber + " " + name);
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
        codexCwd = wd;

        // The frame appears instantly with this placeholder. All the slow session-open work
        // (data-dir reads/writes and the ConPTY/CreateProcessW spawn) runs off the SWT UI
        // thread in startSessionOpen(), so the whole app stays responsive.
        Composite loading = new Composite(this, SWT.NONE);
        loading.setLayout(new GridLayout(1, false));
        loading.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        Label loadingLabel = new Label(loading, SWT.NONE);
        loadingLabel.setText("Starting session...");
        layout(true, true);

        startSessionOpen(wd, loading);
    }

    /**
     * Off-UI-thread session open: every blocking step runs on a daemon worker; the UI thread
     * is touched only to build the widget tree. The launch command is resolved first, then we
     * hop to the UI thread to build widgets, then back off-thread to spawn the process.
     */
    private void startSessionOpen(Path wd, Composite loading) {
        final Path chatsDir = subapp().getChatsDir();
        sessionOpenWorker = new Thread(() -> {
            try {
                // ---- blocking I/O, off the UI thread ----
                // Resume iff the session file already exists (it is created together with the
                // first launch, so its presence on a later open means we launched before).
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

                // MCP config — same scheme as the HR frames ({uuid}_mcp.json).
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

                subapp().createSessionContext(frameUuid, wdStr, mcpConfig.getDirs());

                // A previously-launched session with no recorded Codex id (discovery failed or
                // timed out) can only start a new Codex thread; say so rather than fail.
                final boolean resumeCodex = resume && codexSessionId != null;
                if (resume && !resumeCodex) {
                    log.warn("Codex UI #{}: no Codex session id recorded; starting a new Codex thread", displayNumber);
                }
                final String command = buildCommand(resumeCodex);
                log.info("Codex UI #{} launch: {}", displayNumber, command);

                // ---- build the widget tree on the UI thread (cheap) ----
                org.eclipse.swt.widgets.Display display = getDisplay();
                if (display == null || display.isDisposed()) return;
                display.syncExec(() -> {
                    if (isDisposed()) return;
                    loading.dispose();
                    buildSessionUi(command, resumeCodex, wd, wdStr);
                    layout(true, true);
                });

                // ---- spawn the process off the UI thread ----
                if (isDisposed() || terminal == null || terminal.isDisposed()) return;
                // Snapshot the sessions folder right before the spawn so the waiter can tell
                // the new rollout from pre-existing ones.
                final Path codexHome = subapp().resolvedCodexHome();
                final Set<Path> before = codexSessionId == null
                        ? CodexTranscriptReader.snapshotRecent(codexHome) : Set.of();
                log.info("Codex UI #{} executing: {}", displayNumber, command);
                terminal.start();

                // Keeps the file at >1 line so a later open resumes (see resume above).
                if (!resume) {
                    appendLaunchMarker();
                }

                if (!isDisposed() && codexSessionId == null) {
                    startSessionIdWaiter(codexHome, before, wd);
                }
            } catch (Throwable e) {
                log.error("Codex UI #{} session open failed", displayNumber, e);
            }
        }, "codex-ui-open-" + displayNumber);
        sessionOpenWorker.setDaemon(true);
        sessionOpenWorker.start();
    }

    /**
     * Build the session's widget tree (UI thread). The header values, mcpConfig dirs and the
     * launch {@code command} have already been resolved off-thread; this method only
     * creates/wires SWT widgets. The terminal control is created here but started later.
     */
    private void buildSessionUi(String command, boolean resumeCodex, Path wd, String wdStr) {
        // Toolbar — read-only labels (interactive flags are fixed at launch).
        Composite toolbar = new Composite(this, SWT.BORDER);
        toolbar.setLayout(new GridLayout(5, false));
        toolbar.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        Label nameLabel = new Label(toolbar, SWT.NONE);
        nameLabel.setText("#" + displayNumber + " " + (chatName != null ? chatName : "Codex"));

        Label wdLabel = new Label(toolbar, SWT.NONE);
        wdLabel.setText(wdStr);
        wdLabel.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        Label modelLabel = new Label(toolbar, SWT.NONE);
        modelLabel.setText(model);

        Label sandboxLabel = new Label(toolbar, SWT.NONE);
        sandboxLabel.setText(sandbox);

        Label approvalLabel = new Label(toolbar, SWT.NONE);
        approvalLabel.setText(approval);

        // Vertical sash: tabs on top, HR-style input area on the bottom.
        DS_SashForm sashForm = new DS_SashForm(this, SWT.VERTICAL);
        sashForm.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        tabFolder = new CTabFolder(sashForm, SWT.TOP);
        tabFolder.setSimple(true);

        CTabItem termTab = new CTabItem(tabFolder, SWT.NONE);
        termTab.setText("Terminal");
        java.util.Map<String, String> envOverride = subapp().codexEnvOverride();
        terminal = new TerminalControl(tabFolder, getApp(), command, wd, envOverride);
        terminal.setOnOutput(this::onTerminalOutput);
        termTab.setControl(terminal);

        // Transcript tab — Codex's rollout, rendered by the shared TranscriptView.
        transcriptTab = new CTabItem(tabFolder, SWT.NONE);
        transcriptTab.setText("Transcript");
        transcriptView = new TranscriptView(tabFolder, getApp(), new TranscriptView.Source() {
            @Override
            public Path locate() {
                String id = codexSessionId;
                if (id == null) return null;
                return CodexTranscriptReader.locate(subapp().resolvedCodexHome(), id);
            }

            @Override
            public CcTranscriptReader.Tail parseFrom(Path file, long fromOffset, boolean showAll) throws IOException {
                return CodexTranscriptReader.parseFrom(file, fromOffset, showAll);
            }

            @Override
            public String notFoundNote() {
                return "No Codex transcript found yet.\nSend a message in the Terminal tab to begin.";
            }
        }, "Codex:", transcriptShowAll, v -> {
            transcriptShowAll = v;
            saveCfg(); // persist the toggle via the frame's @DS_ORM suffix
        });
        transcriptTab.setControl(transcriptView);
        tabFolder.addListener(SWT.Selection, e -> {
            if (tabFolder.getSelection() == transcriptTab) {
                transcriptView.onRevealed();
            }
        });

        // Tracked files — double-click an entry to insert "re-read <path>" into the input box.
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

        // Properties tab.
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
        propertiesInfo = buildPropertiesInfo(command, wdStr, resumeCodex);
        renderSessionIdLine();

        // Launch knobs: editable for existing sessions; rewrite the header, picked up on next resume.
        Label propsModelLabel = new Label(props, SWT.NONE);
        propsModelLabel.setText("Model (effective after next resume):");
        propsModelLabel.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));

        Combo propsModelCombo = new Combo(props, SWT.DROP_DOWN);
        propsModelCombo.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));
        for (String m : MODELS) propsModelCombo.add(m);
        propsModelCombo.setText(model);
        propsModelCombo.addListener(SWT.Selection, e -> updateModel(propsModelCombo.getText()));
        propsModelCombo.addListener(SWT.DefaultSelection, e -> updateModel(propsModelCombo.getText()));
        propsModelCombo.addListener(SWT.FocusOut, e -> updateModel(propsModelCombo.getText()));

        Label effortLabel = new Label(props, SWT.NONE);
        effortLabel.setText("Reasoning effort (effective after next resume):");
        effortLabel.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));

        Combo effortCombo = new Combo(props, SWT.DROP_DOWN | SWT.READ_ONLY);
        effortCombo.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));
        for (String s : REASONING_EFFORTS) effortCombo.add(s);
        selectOrAdd(effortCombo, reasoningEffort);
        effortCombo.addListener(SWT.Selection, e -> {
            reasoningEffort = effortCombo.getText();
            updateHeader("reasoningEffort -> " + reasoningEffort, h -> h.put("reasoningEffort", reasoningEffort));
        });

        Label sandboxPropsLabel = new Label(props, SWT.NONE);
        sandboxPropsLabel.setText("Sandbox (effective after next resume):");
        sandboxPropsLabel.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));

        Combo sandboxCombo = new Combo(props, SWT.DROP_DOWN | SWT.READ_ONLY);
        sandboxCombo.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));
        for (String s : SANDBOXES) sandboxCombo.add(s);
        selectOrAdd(sandboxCombo, sandbox);
        sandboxCombo.addListener(SWT.Selection, e -> {
            sandbox = sandboxCombo.getText();
            updateHeader("sandbox -> " + sandbox, h -> h.put("sandbox", sandbox));
        });

        Label approvalPropsLabel = new Label(props, SWT.NONE);
        approvalPropsLabel.setText("Approval (effective after next resume):");
        approvalPropsLabel.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));

        Combo approvalCombo = new Combo(props, SWT.DROP_DOWN | SWT.READ_ONLY);
        approvalCombo.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));
        for (String s : APPROVALS) approvalCombo.add(s);
        selectOrAdd(approvalCombo, approval);
        approvalCombo.addListener(SWT.Selection, e -> {
            approval = approvalCombo.getText();
            updateHeader("approval -> " + approval, h -> h.put("approval", approval));
        });

        Button shellToggle = new Button(props, SWT.CHECK);
        shellToggle.setText("Disable Codex built-in shell tools (MCP tools only; effective after next resume)");
        GridData shellToggleData = new GridData(SWT.LEFT, SWT.TOP, false, false);
        shellToggleData.horizontalSpan = 2;
        shellToggle.setLayoutData(shellToggleData);
        shellToggle.setSelection(disableShellTools);
        shellToggle.addListener(SWT.Selection, e -> {
            disableShellTools = shellToggle.getSelection();
            updateHeader("disableShellTools -> " + disableShellTools,
                    h -> h.put("disableShellTools", disableShellTools));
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

        // Bottom panel: a fixed "Thinking..." bar above the input area, so the SashForm
        // still has exactly two children (tabFolder, bottomPanel).
        Composite bottomPanel = new Composite(sashForm, SWT.NONE);
        GridLayout bottomLayout = new GridLayout(1, false);
        bottomLayout.marginWidth = 0;
        bottomLayout.marginHeight = 0;
        bottomLayout.verticalSpacing = 0;
        bottomPanel.setLayout(bottomLayout);

        thinkingBar = new Composite(bottomPanel, SWT.BORDER);
        thinkingBar.setLayout(new GridLayout(1, false));
        thinkingBar.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        thinkingLabel = new Label(thinkingBar, SWT.NONE);
        thinkingLabel.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        thinkingLabel.setText(" "); // reserve a constant one-line height when idle

        inputArea = new ChatInputAreaWithAttachments(bottomPanel, SWT.NONE, getApp());
        inputArea.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        inputArea.setSendListener(this::sendInputToTerminal);
        inputArea.setBlurbButtonListener(e -> showBlurbs());
        inputArea.getInputText().addListener(SWT.FocusIn, e -> SnippetsFrame.registerSnippetTarget(this));
        inputArea.getInputText().addListener(SWT.FocusIn, e -> startBackupTimer());
        inputArea.getInputText().addListener(SWT.FocusOut, e -> stopBackupTimer());
        sashForm.setWeights(new int[]{4, 1});

        populateDirList();
        tabFolder.setSelection(0);

        // The header (chatName/workingDirectory) was restored off-thread after the framework
        // first routed this frame and read getTitle(), so refresh the tab title now.
        updateTabText();
    }

    private static void selectOrAdd(Combo combo, String value) {
        int idx = java.util.Arrays.asList(combo.getItems()).indexOf(value);
        if (idx >= 0) combo.select(idx);
        else { combo.add(value); combo.select(combo.getItemCount() - 1); }
    }

    private void updateModel(String text) {
        String m = text == null ? "" : text.trim();
        if (m.isEmpty()) m = DEFAULT_MODEL;
        if (m.equals(model)) return;
        model = m;
        updateHeader("model -> " + model, h -> h.put("model", model));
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
    // Codex session id discovery
    // =========================================================================

    /**
     * Poll (off the UI thread) for the rollout Codex writes for this launch: a file that was
     * not in {@code before} and whose session_meta cwd matches ours. The subapp arbitrates
     * claims so two frames launched seconds apart in the same directory never share one id.
     * When found, record it in the header and show it in Properties; the Transcript tab then
     * locates the file on its next tick.
     */
    private void startSessionIdWaiter(Path codexHome, Set<Path> before, Path cwd) {
        final Set<Path> seen = new HashSet<>(before);
        sessionIdWaiter = new Thread(() -> {
            long deadline = System.currentTimeMillis() + SESSION_ID_WAIT_TIMEOUT_MS;
            CodexTranscriptReader.Discovered found = null;
            while (System.currentTimeMillis() < deadline && !Thread.currentThread().isInterrupted()) {
                CodexTranscriptReader.Discovered d = CodexTranscriptReader.findNew(codexHome, seen, cwd);
                if (d != null) {
                    if (subapp().claimCodexSession(d.sessionId())) {
                        found = d;
                        break;
                    }
                    seen.add(d.file()); // another frame's session; keep looking
                    continue;
                }
                try {
                    Thread.sleep(SESSION_ID_POLL_INTERVAL_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
            if (found == null) {
                log.warn("Codex UI #{}: no Codex rollout appeared within {} ms; session cannot be resumed later",
                        displayNumber, SESSION_ID_WAIT_TIMEOUT_MS);
                org.eclipse.swt.widgets.Display d0 = getDisplay();
                if (d0 != null && !d0.isDisposed()) {
                    d0.asyncExec(() -> { if (!isDisposed()) renderSessionIdLine(); });
                }
                return;
            }
            final CodexTranscriptReader.Discovered result = found;
            log.info("Codex UI #{}: Codex session id {} ({})", displayNumber, result.sessionId(), result.file());
            org.eclipse.swt.widgets.Display display = getDisplay();
            if (display == null || display.isDisposed()) return;
            display.asyncExec(() -> onCodexSessionId(result.sessionId()));
        }, "codex-ui-session-id-waiter-" + displayNumber);
        sessionIdWaiter.setDaemon(true);
        sessionIdWaiter.start();
    }

    /** On the UI thread: record the Codex id in the header and show it in Properties. */
    private void onCodexSessionId(String id) {
        if (isDisposed()) return;
        this.codexSessionId = id;
        updateHeader("codexSessionId -> " + id, h -> h.put("codexSessionId", id));
        renderSessionIdLine();
    }

    /** (Re)render the Properties launch summary with the current Codex session id. */
    private void renderSessionIdLine() {
        if (infoText == null || infoText.isDisposed() || propertiesInfo == null) return;
        String val;
        if (codexSessionId != null) {
            val = codexSessionId;
        } else if (sessionIdWaiter != null && !sessionIdWaiter.isAlive()) {
            val = "(not found - this session cannot be resumed by the app)";
        } else {
            val = "(waiting...)";
        }
        infoText.setText(propertiesInfo + "\nCodex id    : " + val);
    }

    /**
     * Rewrite the session-file header (line 0) in place: parse it, apply {@code mutator},
     * write it back, preserving line 0's other fields and all subsequent marker lines.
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
            log.info("Codex UI #{}: updated header: {}", displayNumber, what);
        } catch (Exception e) {
            log.error("Failed to update header ({}): {}", what, sessionFile, e);
        }
    }

    /** Sort the tracked files by path and mirror them into the list widget (model first). */
    private void refreshTrackedList() {
        trackedFiles.sort(PathOrder::comparePaths);
        if (trackedList == null || trackedList.isDisposed()) return;
        trackedList.removeAll();
        for (String path : trackedFiles) {
            trackedList.add(path);
        }
    }

    private void saveTrackedFiles() {
        updateHeader("trackedFiles -> " + trackedFiles.size() + " file(s)",
                h -> h.set("trackedFiles", mapper.valueToTree(trackedFiles)));
    }

    // =========================================================================
    // Command construction
    // =========================================================================

    /**
     * Build the single Windows command line for the interactive {@code codex}. The per-session
     * hr-mcp server is injected with a {@code -c} config override (TOML dotted key), so the
     * user's config.toml is untouched. {@code resumeCodex} selects {@code codex resume <id>}.
     */
    private String buildCommand(boolean resumeCodex) {
        StringBuilder cmd = new StringBuilder("codex");
        if (resumeCodex) {
            cmd.append(" resume ").append(codexSessionId);
        }
        if (model != null && !model.isEmpty() && !DEFAULT_MODEL.equals(model)) {
            cmd.append(" -m ").append(q(model));
        }
        if (sandbox != null && !sandbox.isEmpty()) {
            cmd.append(" -s ").append(sandbox);
        }
        if (approval != null && !approval.isEmpty()) {
            cmd.append(" -a ").append(approval);
        }
        if (reasoningEffort != null && !reasoningEffort.isEmpty() && !"default".equals(reasoningEffort)) {
            cmd.append(" -c ").append(q("model_reasoning_effort=\"" + reasoningEffort + "\""));
        }
        // Both shell tools must go, or the model still has a shell via the other one.
        if (disableShellTools) {
            cmd.append(" -c features.shell_tool=false -c features.unified_exec=false");
        }
        String mcpUrl = "http://localhost:" + subapp().getMcpPort() + "/" + frameUuid + "/mcp";
        cmd.append(" -c ").append(q("mcp_servers.hr-mcp.url=\"" + mcpUrl + "\""));
        // hr-mcp is this app's own server: pre-approve every tool call on it so the TUI never
        // stops to ask (per-server key; the -a policy still governs Codex's own commands).
        cmd.append(" -c ").append(q("mcp_servers.hr-mcp.default_tools_approval_mode=\"approve\""));

        // Initial prompt as the positional arg — only on first launch, so reopening
        // (resume) doesn't re-send it.
        if (!resumeCodex && initialPrompt != null && !initialPrompt.trim().isEmpty()) {
            cmd.append(" ").append(q(initialPrompt.trim()));
        }
        return cmd.toString();
    }

    /** Quote an argument for CreateProcessW (double-quote, escaping embedded quotes). */
    private static String q(String s) {
        return "\"" + s.replace("\"", "\\\"") + "\"";
    }

    /** Read-only launch summary for the Properties tab. */
    private String buildPropertiesInfo(String command, String wdStr, boolean resumeCodex) {
        StringBuilder sb = new StringBuilder();
        sb.append("Codex home  : ").append(subapp().codexHomeLabel()).append('\n');
        sb.append("Working dir : ").append(wdStr).append('\n');
        sb.append("HR session  : ").append(frameUuid).append(resumeCodex ? "  (resume)" : "  (new)").append('\n');
        sb.append("Model       : ").append(DEFAULT_MODEL.equals(model) ? "default (Codex config)" : model).append('\n');
        sb.append("Effort      : ").append(reasoningEffort).append('\n');
        sb.append("Sandbox     : ").append(sandbox).append('\n');
        sb.append("Approval    : ").append(approval).append('\n');
        sb.append("Shell tools : ").append(disableShellTools ? "disabled (MCP tools only)" : "Codex built-in").append('\n');
        sb.append('\n');
        sb.append("Command line:\n").append(command).append('\n');
        sb.append('\n');
        sb.append("First message:\n")
                .append(initialPrompt != null && !initialPrompt.isBlank() ? initialPrompt.trim() : "(none)");
        return sb.toString();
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
                                || name.endsWith("_" + uuid + ".json");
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
                    .put("kind", CodexUiSubapp.SESSION_KIND);
            if (initialPrompt != null) header.put("initialPrompt", initialPrompt);
            if (model != null) header.put("model", model);
            if (reasoningEffort != null) header.put("reasoningEffort", reasoningEffort);
            if (sandbox != null) header.put("sandbox", sandbox);
            if (approval != null) header.put("approval", approval);
            header.put("disableShellTools", disableShellTools);
            header.set("trackedFiles", mapper.valueToTree(trackedFiles));
            Files.writeString(file, mapper.writeValueAsString(header) + "\n", StandardCharsets.UTF_8);
            log.info("Created Codex UI session file: {}", file);
            return file;
        } catch (Exception e) {
            log.error("Failed to create Codex UI session file", e);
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
            if (initialPrompt == null) initialPrompt = h.path("initialPrompt").asText(null);
            String m = h.path("model").asText(null);
            if (m != null) model = m;
            String eff = h.path("reasoningEffort").asText(null);
            if (eff != null) reasoningEffort = eff;
            String sb = h.path("sandbox").asText(null);
            if (sb != null) sandbox = sb;
            String ap = h.path("approval").asText(null);
            if (ap != null) approval = ap;
            disableShellTools = h.path("disableShellTools").asBoolean(disableShellTools);
            String cid = h.path("codexSessionId").asText(null);
            if (cid != null && !cid.isEmpty()) {
                codexSessionId = cid;
                subapp().claimCodexSession(cid);
            }
            JsonNode trackedNode = h.path("trackedFiles");
            if (trackedNode.isArray()) {
                List<String> tracked = new ArrayList<>();
                for (JsonNode t : trackedNode) tracked.add(t.asText());
                tracked.sort(PathOrder::comparePaths);
                trackedFiles = tracked;
            }
        } catch (Exception e) {
            log.error("Failed to read Codex UI session header: {}", sessionFile, e);
        }
    }

    // =========================================================================
    // MCP config (per-session sandbox; same wiring as the HR frames)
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
        String wdStr = workingDirectory != null ? workingDirectory : getApp().getWorkingDirectory().toString();
        subapp().createSessionContext(frameUuid, wdStr, mcpConfig.getDirs());
    }

    private Path mcpConfigPathFromSession(Path sessionFilePath) {
        if (sessionFilePath == null) return null;
        String name = sessionFilePath.getFileName().toString();
        String mcpName = name.replaceFirst("\\.json$", "_mcp.json");
        return sessionFilePath.getParent().resolve(mcpName);
    }

    // =========================================================================
    // Input area -> interactive terminal
    // =========================================================================

    /**
     * Inject the input area's text into the interactive Codex TUI. Line breaks are written as
     * Ctrl+J (LF), which the TUI inserts as a newline, and a single trailing CR submits. When
     * the TUI has enabled bracketed paste, the body is delivered as one paste so a fast bulk
     * write can't outrun input handling.
     */
    private void sendInputToTerminal() {
        String text = inputArea.getText();
        List<Path> files = inputArea.getAttachedFiles();
        if ((text == null || text.trim().isEmpty()) && files.isEmpty()) return;

        // Persist the message FIRST so a send can never be silently lost.
        String typed = (text == null) ? "" : text;
        log.info("Codex UI #{} send ({} attachment(s)): {}", displayNumber, files.size(), typed);
        if (!typed.isBlank()) {
            saveInputBackup(typed);
        }

        if (terminal == null || terminal.isDisposed() || !terminal.isRunning()) {
            log.warn("Codex UI #{}: terminal not running — message backed up but NOT delivered", displayNumber);
            return;
        }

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
        startThinking();

        String body = prompt.toString().replace("\r\n", "\n").replace('\r', '\n');
        while (body.endsWith("\n")) body = body.substring(0, body.length() - 1);
        var engine = terminal.getEngine();
        // ESC is the octal escape \033 to dodge the unicode-escape write hazard.
        if (engine.getBuffer().isBracketedPaste()) {
            engine.write("\033[200~" + body + "\033[201~");
        } else {
            engine.write(body);
        }
        submitBodyWrittenMs = System.currentTimeMillis();
        scheduleSubmitCr(submitBodyWrittenMs + SUBMIT_MAX_WAIT_MS);
    }

    /**
     * Write the lone CR once terminal output has settled (body ingested) and the minimum
     * delay since the body write has passed, or the deadline passes. The floor guards the
     * paste-burst window even when the echo is instant.
     */
    private void scheduleSubmitCr(long deadline) {
        if (terminal == null || terminal.isDisposed() || !terminal.isRunning()) return;
        long now = System.currentTimeMillis();
        boolean pastFloor = now - submitBodyWrittenMs >= SUBMIT_MIN_DELAY_MS;
        if ((pastFloor && now - lastOutputMs >= SUBMIT_QUIET_MS) || now >= deadline) {
            terminal.getEngine().write("\r");
            return;
        }
        getDisplay().timerExec(SUBMIT_POLL_MS, () -> scheduleSubmitCr(deadline));
    }

    // =========================================================================
    // "Thinking..." activity indicator (driven by terminal output)
    // =========================================================================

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
        thinkingLabel.setText(" ");
    }

    // =========================================================================
    // Input draft backup
    // =========================================================================

    private void startBackupTimer() {
        if (backupTimerActive) return;
        backupTimerActive = true;
        scheduleBackupCheck();
        log.trace("Codex UI #{} input backup timer started", displayNumber);
    }

    private void stopBackupTimer() {
        backupTimerActive = false;
        log.trace("Codex UI #{} input backup timer stopped", displayNumber);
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
            Path backupFile = backupDir.resolve(timestamp + "_d" + displayNumber + "_" + (++inputBackupSeq) + ".txt");
            Files.writeString(backupFile, text, StandardCharsets.UTF_8);
            log.trace("Codex UI #{} input backed up to {}", displayNumber, backupFile.getFileName());
        } catch (IOException e) {
            log.warn("Codex UI #{} failed to backup input: {}", displayNumber, e.getMessage());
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

    private void insertReReadForSelection() {
        for (String path : trackedList.getSelection()) {
            insertReReadLine(path);
        }
    }

    /** Insert {@code re-read <path>} into the input box as its own line. */
    private void insertReReadLine(String path) {
        if (inputArea == null || inputArea.isDisposed()) return;
        org.eclipse.swt.widgets.Text text = inputArea.getInputText();
        int caret = text.getCaretPosition();
        boolean atLineStart = caret == 0 || text.getText().charAt(caret - 1) == '\n';
        inputArea.insertAtCaret((atLineStart ? "" : "\n") + "re-read " + path + "\n");
    }

    /** Same blurb picker as the HR frames, against the shared blurb store. */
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
        if (transcriptView != null && !transcriptView.isDisposed()) {
            transcriptView.onAppConfigChanged();
        }
    }

    @Override
    public void handleCloseRequest() {
        log.debug("Codex UI frame #{} close requested", displayNumber);
        if (transcriptView != null && !transcriptView.isDisposed()) {
            transcriptView.stopPolling();
        }
        stopBackupTimer();
        if (sessionOpenWorker != null) {
            sessionOpenWorker.interrupt();
        }
        if (sessionIdWaiter != null) {
            sessionIdWaiter.interrupt();
        }
        if (terminal != null) {
            terminal.setOnOutput(null);
            terminal.stop();
        }
        if (getDisplay() != null && !getDisplay().isDisposed()) {
            getDisplay().timerExec(-1, this::thinkingTick);
        }
        super.handleCloseRequest();
    }
}
