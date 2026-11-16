package com.sodol.japp.subapps.ucai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.core.ContentFrame;
import com.sodol.japp.core.FrameStateTransition;
import com.sodol.japp.core.PanelName;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.japp.core.swt.DS_SashForm;
import com.sodol.japp.shared.BlurbDialog;
import com.sodol.japp.shared.TrackedFilesPanel;
import com.sodol.japp.subapps.default_subapp.snippets.SnippetsFrame;
import com.sodol.japp.subapps.headless_rider.ChatInputAreaWithAttachments;
import com.sodol.japp.subapps.headless_rider.FastTrackCfg;
import com.sodol.japp.subapps.headless_rider.FastTrackSplit;
import com.sodol.japp.subapps.headless_rider.InputBackupDialog;
import com.sodol.japp.subapps.headless_rider.InputBackupStore;
import com.sodol.japp.subapps.headless_rider.TranscriptView;
import com.sodol.ucai.session.SessionRawMessages;
import com.sodol.ucai.codex.CodexAgent;
import com.sodol.ucai.codex.CodexConfig;
import com.sodol.ucai.codex.CodexStore;
import com.sodol.ucai.codex.CodexTranscript;
import com.sodol.ucai.session.Session;
import com.sodol.ucai.session.SessionAgent;
import com.sodol.ucai.session.SessionConfig;
import com.sodol.ucai.session.SessionData;
import com.sodol.ucai.session.SessionStore;
import com.sodol.ucai.session.AgentModels;
import com.sodol.ucai.session.AgentType;
import com.sodol.ucai.project.ProjectStore;
import com.sodol.ucai.claude.ClaudeConfig;
import com.sodol.ucai.claude.ClaudeStore;
import com.sodol.ucai.claude.ClaudeTranscript;
import com.sodol.ucai.codex_terminal.CodexTerminalConfig;
import com.sodol.ucai.codex_terminal.CodexTerminalFollower;
import com.sodol.ucai.codex_terminal.CodexTerminalStore;
import com.sodol.ucai.qwen.QwenConfig;
import com.sodol.ucai.qwen.QwenStore;
import com.sodol.ucai.qwen.QwenTranscript;
import com.sodol.ucai.anthropic.AnthropicConfig;
import com.sodol.ucai.anthropic.AnthropicStore;
import com.sodol.ucai.anthropic.AnthropicTranscript;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.CTabFolder;
import org.eclipse.swt.custom.CTabItem;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;

import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/** HR's chat layout and shared widgets, backed by a UCAI session and a programmatic agent. */
public final class SessionChatFrame extends ContentFrame implements DS_SingleRowCfg {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    @DS_ORM protected String sessionId;
    @DS_ORM protected String caption = "Session";
    @DS_ORM protected boolean transcriptShowAll;
    @DS_ORM protected boolean rawPretty = true;
    @DS_ORM protected int selectedTab;
    @DS_ORM protected int transcriptWeight = 4;
    @DS_ORM protected int inputWeight = 1;
    /** Fast track section under the transcript, inside the Transcript tab. */
    @DS_ORM protected FastTrackCfg fastTrack = new FastTrackCfg();
    static final String AUTO_CONTINUE_TEXT = "review, verify you completed the task in full, if not, continue. "
            + "If complete, call the " + TaskCompleteTool.NAME + " tool.";
    @DS_ORM protected boolean autoContinue;
    @DS_ORM protected String autoContinueText = AUTO_CONTINUE_TEXT;
    @DS_ORM protected int autoContinueLimit = 20;
    /** Review messages sent since the user's own last message; the limit caps it. */
    private int autoContinueCount;
    private String autoContinueStoppedAt;
    private Button autoContinueCheck;
    private Label autoContinueNote;
    private final UcaiSubapp subapp;
    private final Display display;
    private ProjectStore store;
    private SessionAgent agent;
    private SessionData data;
    private AgentType type;
    private boolean loading;
    private boolean layoutLogPending;
    private boolean writable;
    private boolean closing;
    private ChatInputAreaWithAttachments input;
    private InputBackupStore backup;
    private TranscriptView transcript;
    private TranscriptView.IncrementalSource projection;
    private TranscriptView rawMessages;
    private com.sodol.japp.subapps.codex_ui.CodexParticipantPanel observer;
    private com.sodol.japp.subapps.terminal.TerminalControl terminal;
    private CTabItem terminalTab;
    private CodexTerminalFollower follower;
    private TrackedFilesPanel trackedFiles;
    private FastTrackSplit transcriptSplit;
    private CTabFolder tabs;
    private DS_SashForm sash;
    private Label header, status;
    private Combo modelCombo, effortCombo;
    private List<AgentModels.Choice> modelChoices;
    private boolean modelApplying, catalogueRequested, initialPromptSent;
    private Button stopButton;
    private Listener escapeListener;
    private boolean statusActive, interrupting;
    private String statusMessage = "Ready";
    private long activityStarted;
    /**
     * Runs for the life of the frame: Stop follows live agent state, so it has to be re-checked
     * even when no status event arrives. Only the elapsed-time text needs the full refresh.
     */
    private final Runnable statusTicker = new Runnable() {
        @Override public void run() {
            if (isDisposed()) return;
            if (statusActive) refreshStatus(); else refreshStopButton();
            display.timerExec(1000, this);
        }
    };
    private Text properties;
    private SessionSettingsDialog settingsDialog;
    private AgentRequestDialog requestDialog;
    private final ArrayDeque<JsonNode> pendingRequests = new ArrayDeque<>();
    private JsonNode lastDraft;
    private boolean draftSaving;
    private String submissionId;
    private JsonNode submittedDraft;

    public SessionChatFrame(UcaiSubapp subapp, UUID id) {
        super(subapp);
        this.subapp = subapp;
        this.display = getDisplay();
        sessionId = id.toString();
    }

    public UUID id() { return UUID.fromString(sessionId); }
    public Session session() { return data == null ? null : data.session(); }
    /** A CLI session takes its input in the terminal; the chat box has nothing to submit through. */
    private boolean inputUsable() { return writable && type != AgentType.CODEX_TERMINAL; }
    public boolean providesMcp() {
        return data != null && data.config().mcpEnabled && data.config().mcpDesktopTools && writable && !closing;
    }
    // ContentFrame registers the tab during super(), before this class's field initializers run.
    @Override public String getTitle() { return caption == null || caption.isBlank() ? "Session" : caption; }
    @Override public PanelName getDefaultPanel() { return PanelName.CENTER_RIGHT; }

    @Override public void createContent() {
        log.debug("Session {}: creating chat content, frameState={}, bounds={}", sessionId, getFrameState(), getBounds());
        GridLayout layout = new GridLayout(1, false);
        layout.marginHeight = layout.marginWidth = layout.verticalSpacing = 0;
        setLayout(layout);
        header = new Label(this, SWT.BORDER);
        header.setText("Loading session…");
        header.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        Menu menu = new Menu(header);
        header.setMenu(menu);
        menu.addListener(SWT.Show, new Listener() {
            @Override public void handleEvent(Event event) { sessionMenu(menu, true); }
        });
        startAgent();
    }

    private void startAgent() {
        log.debug("Session {}: opening saved session, agentType={}, loading={}, closing={}", sessionId, type, loading, closing);
        if (loading || closing) return;
        store = subapp.sessionStore();
        if (type != null) {
            agent = type.agent(store, id(), new AgentListener(), null, subapp.agentHomes(), subapp.qwenSettings(),
                    subapp.anthropicSettings(), subapp::claudeChannelServer);
            log.debug("Session {}: loading {} history", sessionId, type);
            agent.open();
            return;
        }
        loading = true;
        final ProjectStore database = store;
        java.util.concurrent.CompletableFuture.runAsync(new Runnable() {
            @Override public void run() {
                try {
                    final Session loaded = new SessionStore(database.database(), database.schema()).load(id());
                    final AgentType loadedType = AgentType.of(loaded);
                    log.debug("Session {}: metadata loaded, agentType={}, state={}, archived={}",
                            sessionId, loadedType, loaded.state(), loaded.archived());
                    ui(new Runnable() {
                        @Override public void run() { loading = false; type = loadedType; startAgent(); }
                    });
                } catch (Exception error) {
                    ui(new Runnable() {
                        @Override public void run() {
                            loading = false;
                            log.error("Session {}: metadata load failed", sessionId, error);
                            header.setText("Session could not be loaded. Right-click to retry.");
                            subapp.showError(error);
                        }
                    });
                }
            }
        });
    }

    private void buildChat() {
        log.debug("Session {}: building chat, agentType={}, selectedTab={}, weights={}:{}",
                sessionId, type, selectedTab, transcriptWeight, inputWeight);
        sash = new DS_SashForm(this, SWT.VERTICAL);
        sash.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        tabs = new CTabFolder(sash, SWT.TOP);
        tabs.setSimple(true);
        CTabItem transcriptTab = new CTabItem(tabs, SWT.NONE);
        transcriptTab.setText("Transcript");
        projection = switch (type) {
            case CODEX -> new CodexTranscript(new CodexStore(store), id());
            case CODEX_TERMINAL -> new com.sodol.ucai.codex_terminal.CodexTerminalTranscript(
                    new com.sodol.ucai.codex_terminal.CodexTerminalStore(store), id());
            case CLAUDE -> new ClaudeTranscript(new ClaudeStore(store), id());
            case ANTHROPIC -> new AnthropicTranscript(new AnthropicStore(store), id());
            case QWEN -> new QwenTranscript(new QwenStore(store), id());
        };
        // The transcript is a WebView2; it is created in its final parent rather than reparented later.
        transcriptSplit = new FastTrackSplit(tabs);
        transcript = new TranscriptView(transcriptSplit, getApp(), projection, type.label + ":", transcriptShowAll,
                new Consumer<Boolean>() {
                    @Override public void accept(Boolean value) { transcriptShowAll = value; }
                });
        transcriptTab.setControl(transcriptSplit);
        trackedFiles = new TrackedFilesPanel(tabs, getApp(), getClass().getName() + ":" + sessionId,
                caption + " files", false, new Supplier<Text>() {
                    @Override public Text get() { return input == null || input.isDisposed() ? null : input.getInputText(); }
                }, null);
        transcript.setTrackedFiles(trackedFiles::getTrackedPaths);
        // UCAI saves its settings with the frame suffix, so a flip needs no immediate save.
        transcriptSplit.attach(transcript, trackedFiles, fastTrack, new Runnable() {
            @Override public void run() { }
        });
        CTabItem propertiesTab = new CTabItem(tabs, SWT.NONE);
        propertiesTab.setText("Properties");
        Composite details = new Composite(tabs, SWT.NONE);
        details.setLayout(new GridLayout(1, false));
        propertiesTab.setControl(details);
        properties = new Text(details, SWT.BORDER | SWT.READ_ONLY | SWT.MULTI | SWT.WRAP | SWT.V_SCROLL);
        properties.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        Button edit = new Button(details, SWT.PUSH);
        edit.setText("Edit session settings...");
        edit.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { editSettings(); }
        });
        CTabItem rawTab = new CTabItem(tabs, SWT.NONE);
        rawTab.setText("Raw");
        rawMessages = TranscriptView.raw(tabs, getApp(), new SessionRawMessages(store, type, id()), rawPretty,
                new Consumer<Boolean>() {
                    @Override public void accept(Boolean value) { rawPretty = value; }
                });
        rawTab.setControl(rawMessages);
        final CTabItem rawItem = rawTab;
        transcript.setLocateHandler(new Consumer<Long>() {
            @Override public void accept(Long sequence) {
                tabs.setSelection(rawItem);
                selectedTab = tabs.getSelectionIndex(); // setSelection does not fire SWT.Selection
                rawMessages.onRevealed();
                rawMessages.locate(sequence);
            }
        });
        // An API session's saved events are its whole conversation, so it can branch before any of your messages.
        if (type.isApi()) {
            transcript.setItemMenuExtender(new BiConsumer<Menu, String>() {
                @Override public void accept(Menu menu, String itemId) {
                    if (!itemId.startsWith("user:") || data == null) return;
                    final String turn = itemId.substring("user:".length());
                    final Session source = data.session();
                    MenuItem branch = new MenuItem(menu, SWT.PUSH);
                    branch.setText("Branch from here...");
                    branch.setEnabled(!source.effectiveArchived());
                    branch.addListener(SWT.Selection, new Listener() {
                        @Override public void handleEvent(Event event) { subapp.branchSession(source, turn); }
                    });
                }
            });
        }
        if (type == AgentType.CODEX_TERMINAL) buildTerminal();
        if (type == AgentType.CLAUDE) {
            CTabItem observerTab = new CTabItem(tabs, SWT.NONE);
            observerTab.setText("Codex observer");
            observer = new com.sodol.japp.subapps.codex_ui.CodexParticipantPanel(tabs, getApp(), data.session().label(),
                    Path.of(data.session().workingDirectory()), new com.sodol.ucai.claude.ClaudeObserverSource(new ClaudeStore(store), id()),
                    getApp().getWorkingDirectory().resolve("data_runtime/ucai_observers/" + sessionId + ".jsonl"),
                    new Supplier<Map<String, String>>() {
                        @Override public Map<String, String> get() {
                            try { return subapp.agentHomes().environment(AgentType.CODEX, null); }
                            catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
                        }
                    });
            observer.setTrackedFiles(trackedFiles::getTrackedPaths);
            observerTab.setControl(observer);
        }
        // Last, so the saved tab index of every existing session still points at the same tab.
        if (type != AgentType.CODEX_TERMINAL) buildAutoContinue();
        Composite bottom = new Composite(sash, SWT.NONE);
        GridLayout bottomLayout = new GridLayout(1, false);
        bottomLayout.marginHeight = bottomLayout.marginWidth = bottomLayout.verticalSpacing = 0;
        bottom.setLayout(bottomLayout);
        Composite statusBar = new Composite(bottom, SWT.BORDER);
        GridLayout statusLayout = new GridLayout(4, false);
        statusLayout.marginWidth = 4;
        statusLayout.marginHeight = 2;
        statusBar.setLayout(statusLayout);
        statusBar.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        status = new Label(statusBar, SWT.NONE);
        status.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        status.setText(statusMessage);
        Listener applyModel = new Listener() {
            @Override public void handleEvent(Event event) { applyModelChoice(); }
        };
        // Quick switch for the next turn; Session Settings stays the place to type any other name.
        modelCombo = new Combo(statusBar, SWT.DROP_DOWN | SWT.READ_ONLY);
        modelCombo.setToolTipText("Model used from the next send.");
        modelCombo.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, false, false));
        modelCombo.addListener(SWT.Selection, applyModel);
        effortCombo = new Combo(statusBar, SWT.DROP_DOWN | SWT.READ_ONLY);
        effortCombo.setToolTipText(switch (type) {
            case CODEX -> "Reasoning effort used from the next send.";
            case CODEX_TERMINAL -> "Reasoning effort applied when the terminal next launches Codex.";
            case CLAUDE -> "Claude effort; reconnects and resumes this conversation to apply it.";
            case ANTHROPIC -> "Effort sent with the next request.";
            case QWEN -> "Reasoning effort sent with the next request; it replaces the thinking budget.";
        });
        effortCombo.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, false, false));
        effortCombo.addListener(SWT.Selection, applyModel);
        stopButton = new Button(statusBar, SWT.PUSH);
        stopButton.setText("Stop");
        stopButton.setToolTipText("Interrupt the current turn (Esc)");
        stopButton.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, false, false));
        stopButton.setEnabled(false);
        stopButton.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { interruptAgent(); }
        });
        // The pickers are mouse-only, so keys typed after a pick reach the input rather than change the model.
        statusBar.setTabList(new Control[] { stopButton });
        keepFocusOff(modelCombo);
        keepFocusOff(effortCombo);
        Menu statusMenu = new Menu(status);
        status.setMenu(statusMenu);
        statusMenu.addListener(SWT.Show, new Listener() {
            @Override public void handleEvent(Event event) { sessionMenu(statusMenu, true); }
        });
        input = new ChatInputAreaWithAttachments(bottom, SWT.NONE, getApp());
        input.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        input.setSendListener(this::send);
        input.setHistoryButtonListener(new Listener() {
            @Override public void handleEvent(Event event) { InputBackupDialog.openAndApply(getShell(), getApp(), input); }
        });
        input.setBlurbButtonListener(new Listener() {
            @Override public void handleEvent(Event event) {
                String text = new BlurbDialog(getShell(), input.getBlurbButton().toDisplay(0, 0),
                        getApp(), "hr_blurbs.json").open();
                if (text != null) input.insertAtCaret(text);
            }
        });
        input.setExcavateButtonListener(new Listener() {
            @Override public void handleEvent(Event event) { tabs.setSelection(0); transcript.onRevealed(); }
        });
        input.getInputText().addListener(SWT.FocusIn, new Listener() {
            @Override public void handleEvent(Event event) { SnippetsFrame.registerSnippetTarget(SessionChatFrame.this); }
        });
        escapeListener = new Listener() {
            @Override public void handleEvent(Event event) {
                if (event.keyCode != SWT.ESC || event.stateMask != 0 || !canInterrupt()) return;
                Control focus = display.getFocusControl();
                while (focus != null && focus != SessionChatFrame.this) focus = focus.getParent();
                if (focus == SessionChatFrame.this) { interruptAgent(); event.doit = false; }
            }
        };
        display.addFilter(SWT.KeyDown, escapeListener);
        display.timerExec(-1, statusTicker);
        display.timerExec(1000, statusTicker);
        Menu inputMenu = input.getInputText().getMenu();
        if (inputMenu != null) {
            new MenuItem(inputMenu, SWT.SEPARATOR);
            MenuItem item = new MenuItem(inputMenu, SWT.CASCADE);
            item.setText("Session");
            Menu commands = new Menu(inputMenu);
            item.setMenu(commands);
            commands.addListener(SWT.Show, new Listener() {
                @Override public void handleEvent(Event event) { sessionMenu(commands, true); }
            });
        }
        backup = new InputBackupStore(getApp(), InputBackupStore.Kind.UCAI, data.session().number());
        backup.attach(input);
        restoreDraft(data.draft());
        sash.setWeights(Math.max(1, transcriptWeight), Math.max(1, inputWeight));
        tabs.setSelection(Math.max(0, Math.min(selectedTab, tabs.getItemCount() - 1)));
        // The terminal is where a CLI session is driven, so open there unless a tab was chosen.
        if (terminalTab != null && selectedTab == 0) tabs.setSelection(terminalTab);
        if (type == AgentType.CODEX_TERMINAL)
            input.getInputText().setMessage("Type in the Terminal tab: Codex CLI takes its input there.");
        tabs.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) {
                selectedTab = tabs.getSelectionIndex();
                debugLayout("tab selected");
                if (selectedTab == 0) transcript.onRevealed();
                if (tabs.getSelection().getControl() == rawMessages) rawMessages.onRevealed();
                if (observer != null && tabs.getSelection().getControl() == observer) observer.onRevealed();
            }
        });
        Listener resizeLog = new Listener() {
            @Override public void handleEvent(Event event) {
                if (!log.isDebugEnabled() || layoutLogPending) return;
                layoutLogPending = true;
                display.timerExec(250, new Runnable() {
                    @Override public void run() {
                        layoutLogPending = false;
                        if (!isDisposed()) debugLayout("layout settled");
                    }
                });
            }
        };
        addListener(SWT.Resize, resizeLog);
        sash.addListener(SWT.Resize, resizeLog);
        tabs.addListener(SWT.Resize, resizeLog);
        input.addListener(SWT.Resize, resizeLog);
        layout(true, true);
        debugLayout("chat built");
        resizeLog.handleEvent(null);
        if (tabs.getSelectionIndex() == 0) transcript.onRevealed();
        if (tabs.getSelection().getControl() == rawMessages) rawMessages.onRevealed();
        display.timerExec(2000, this::draftTick);
    }

    /**
     * The interactive Codex CLI, in japp's terminal widget. Codex owns the conversation while it
     * runs, so a follower copies its rollout into UCAI: the transcript tab reads the stored copy,
     * not the file. The rollout directory is sampled immediately before launch, which is how the
     * new session's file is told apart from every other one under the same Codex home.
     */
    private void buildTerminal() {
        CodexTerminalConfig config = (CodexTerminalConfig) data.config();
        terminalTab = new CTabItem(tabs, SWT.NONE);
        terminalTab.setText("Terminal");
        Path directory = Path.of(data.session().workingDirectory());
        java.util.Map<String, String> environment;
        Path codexHome;
        try {
            environment = subapp.agentHomes().environment(AgentType.CODEX_TERMINAL, config.agentHome);
            codexHome = subapp.agentHomes().effective(AgentType.CODEX_TERMINAL, config.agentHome);
        } catch (Exception error) {
            subapp.showError(error);
            return;
        }
        String command = config.command(data.nativeId(), null);
        log.info("Session {}: launching Codex in a terminal: {}", sessionId, command);
        terminal = new com.sodol.japp.subapps.terminal.TerminalControl(tabs, getApp(), command, directory, environment);
        terminalTab.setControl(terminal);
        CodexTerminalStore terminalStore = new CodexTerminalStore(store);
        follower = new CodexTerminalFollower(terminalStore, id(), codexHome, directory, new Consumer<String>() {
            @Override public void accept(final String message) {
                ui(new Runnable() {
                    @Override public void run() { showStatus(message, false); }
                });
            }
        });
        // Sampled immediately before starting, so only this launch's rollout looks new.
        java.util.Set<Path> before = CodexTerminalFollower.snapshot(codexHome);
        terminal.start();
        follower.start(before, data.nativeId(), terminalOffset(terminalStore));
        showStatus(data.nativeId() == null ? "Codex is starting in the terminal" : "Resuming Codex in the terminal", false);
    }

    /** Bytes of the rollout already stored, so a reopened session does not save them twice. */
    private long terminalOffset(CodexTerminalStore terminalStore) {
        try { return terminalStore.load(id()).rolloutOffset(); }
        catch (Exception error) {
            log.warn("Session {}: could not read the stored rollout cursor", sessionId, error);
            return 0;
        }
    }

    /**
     * When a turn completes, the message here goes out by itself, until the agent calls
     * task_complete, the box is unticked, or the limit of messages in a row is reached.
     */
    private void buildAutoContinue() {
        CTabItem autoTab = new CTabItem(tabs, SWT.NONE);
        autoTab.setText("Auto continue");
        Composite page = new Composite(tabs, SWT.NONE);
        page.setLayout(new GridLayout(2, false));
        autoTab.setControl(page);
        autoContinueCheck = new Button(page, SWT.CHECK);
        autoContinueCheck.setText("Auto continue");
        autoContinueCheck.setToolTipText("When a turn completes, send the message below. The agent switches this off by calling "
                + TaskCompleteTool.NAME + ".");
        autoContinueCheck.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 2, 1));
        autoContinueCheck.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) {
                autoContinue = autoContinueCheck.getSelection();
                // Ticking the box by hand starts a fresh run, as a message of the user's own does.
                autoContinueCount = 0;
                autoContinueStoppedAt = null;
                log.debug("Session {}: auto continue switched {} by the user", sessionId, autoContinue ? "on" : "off");
                refreshAutoContinue();
            }
        });
        new Label(page, SWT.NONE).setText("Stop after this many in a row:");
        final Spinner limit = new Spinner(page, SWT.BORDER);
        limit.setValues(Math.max(1, autoContinueLimit), 1, 1000, 0, 1, 10);
        limit.setToolTipText("Sending a message yourself starts the count again.");
        limit.addListener(SWT.Modify, new Listener() {
            @Override public void handleEvent(Event event) { autoContinueLimit = limit.getSelection(); refreshAutoContinue(); }
        });
        Label prompt = new Label(page, SWT.NONE);
        prompt.setText("Message sent when a turn completes:");
        prompt.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 2, 1));
        final Text message = new Text(page, SWT.BORDER | SWT.MULTI | SWT.WRAP | SWT.V_SCROLL);
        message.setText(autoContinueText == null ? "" : autoContinueText);
        message.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true, 2, 1));
        message.addListener(SWT.Modify, new Listener() {
            @Override public void handleEvent(Event event) { autoContinueText = message.getText(); }
        });
        autoContinueNote = new Label(page, SWT.WRAP);
        autoContinueNote.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 2, 1));
        refreshAutoContinue();
    }

    /** The agent gets task_complete only with HR MCP tools and the desktop integration on. */
    private boolean autoContinueToolMissing() {
        return data == null || !data.config().mcpEnabled || !data.config().mcpDesktopTools;
    }

    private void refreshAutoContinue() {
        if (autoContinueCheck == null || autoContinueCheck.isDisposed()) return;
        autoContinueCheck.setSelection(autoContinue);
        autoContinueCheck.setEnabled(inputUsable() && !autoContinueToolMissing());
        int limit = Math.max(1, autoContinueLimit);
        String note;
        if (!inputUsable()) note = "This session is read-only here.";
        else if (autoContinueToolMissing()) note = "Needs HR MCP tools and Desktop MCP integration in Session Settings, "
                + "so the agent can call " + TaskCompleteTool.NAME + ".";
        else if (!autoContinue) note = autoContinueStoppedAt == null ? "Off."
                : "Switched off by the agent (" + TaskCompleteTool.NAME + ") at " + autoContinueStoppedAt + ".";
        else if (autoContinueCount >= limit) note = "Paused: " + autoContinueCount
                + " sent in a row. Send a message yourself to start counting again.";
        else note = "On · " + autoContinueCount + " of " + limit + " sent since your last message.";
        autoContinueNote.setText(note);
        autoContinueNote.getParent().layout(true);
    }

    /** A turn completed and the agent waits for input: send the review message unless something rules it out. */
    private void autoContinueAfterTurn() {
        if (!autoContinue || autoContinueCheck == null || agent == null || !inputUsable() || autoContinueToolMissing()) return;
        String text = autoContinueText == null ? "" : autoContinueText.strip();
        int limit = Math.max(1, autoContinueLimit);
        String skipped = closing ? "the chat is closing"
                : interrupting ? "Stop was pressed"
                : submissionId != null ? "a submission is pending"
                : requestDialog != null && !requestDialog.isDisposed() ? "a request dialog is open"
                : settingsDialog != null && !settingsDialog.isDisposed() ? "Session Settings is open"
                : text.isEmpty() ? "the message is empty"
                : autoContinueCount >= limit ? "the limit of " + limit + " in a row is reached"
                : null;
        if (skipped != null) {
            log.debug("Session {}: auto continue not sent because {}", sessionId, skipped);
            refreshAutoContinue();
            return;
        }
        autoContinueCount++;
        log.info("Session {}: auto continue {} of {}", sessionId, autoContinueCount, limit);
        refreshAutoContinue();
        submit(text, List.of(), null, "Auto continue " + autoContinueCount + "/" + limit + " · submitting…");
    }

    /**
     * task_complete, called on an MCP thread. It waits for the UI, so the box is off before the agent
     * has its answer and so before the turn can complete and ask for another review.
     */
    private String taskComplete() {
        final String[] reply = { "This chat is closed; nothing was changed." };
        try {
            display.syncExec(new Runnable() {
                @Override public void run() {
                    if (isDisposed()) return;
                    boolean wasOn = autoContinue;
                    autoContinue = false;
                    if (wasOn) autoContinueStoppedAt = java.time.LocalTime.now()
                            .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"));
                    log.info("Session {}: the agent called {}, auto continue was {}", sessionId, TaskCompleteTool.NAME, wasOn ? "on" : "off");
                    refreshAutoContinue();
                    reply[0] = wasOn ? "Auto continue is now off; no further review messages will be sent."
                            : "Auto continue was already off; nothing was changed.";
                }
            });
        } catch (org.eclipse.swt.SWTException closed) {
            log.debug("Session {}: {} arrived after the display closed", sessionId, TaskCompleteTool.NAME);
        }
        return reply[0];
    }

    private void debugLayout(String phase) {
        if (!log.isDebugEnabled()) return;
        log.debug("Session {}: {}, frameState={}, frame={}, sash={}, tabs={}, selectedTab={}, transcriptView={}, transcript={}, input={}, inputText={}",
                sessionId, phase, getFrameState(), controlState(this), controlState(sash), controlState(tabs),
                tabs == null || tabs.isDisposed() ? -1 : tabs.getSelectionIndex(),
                transcript == null ? null : Integer.toHexString(System.identityHashCode(transcript)),
                controlState(transcript), controlState(input),
                input == null || input.isDisposed() ? "absent" : controlState(input.getInputText()));
    }

    private static String controlState(Control control) {
        if (control == null) return "absent";
        if (control.isDisposed()) return "disposed";
        return control.getBounds() + ", visible=" + control.isVisible() + ", enabled=" + control.isEnabled();
    }

    private void sessionMenu(Menu menu, boolean clear) {
        if (clear) for (MenuItem item : menu.getItems()) item.dispose();
        if (agent == null) { command(menu, "Reload Session", this::startAgent); return; }
        command(menu, "Connect / Resume", new Runnable() {
            @Override public void run() {
                log.debug("Session {}: Connect / Resume invoked, closed={}", sessionId, agent.isClosed());
                if (agent.isClosed()) startAgent();
                showStatus("Connecting…", true);
                agent.connect();
            }
        });
        command(menu, "Interrupt turn\tEsc", this::interruptAgent);
        command(menu, "Respond to " + type.label + "...", this::showNextRequest);
        command(menu, "Session Settings...", this::editSettings);
        if (data != null && data.config() instanceof ClaudeConfig claude && claude.usesChannel(subapp.claudeChannelServer()))
            command(menu, "Push input through Claude channel", this::pushChannel);
        if (data != null) {
            if (!data.config().initialPrompt.isBlank()) command(menu, "Insert Default Initial Prompt", new Runnable() {
                @Override public void run() { if (input != null && writable) input.insertAtCaret(data.config().initialPrompt); }
            });
            command(menu, "Rename Session...", new Runnable() {
                @Override public void run() { subapp.renameSession(data.session()); }
            });
            if (!data.config().initialPrompts.isEmpty()) {
                MenuItem parent = new MenuItem(menu, SWT.CASCADE);
                parent.setText("Insert Initial Prompt");
                Menu prompts = new Menu(menu);
                parent.setMenu(prompts);
                for (var entry : data.config().initialPrompts.entrySet()) {
                    final String body = entry.getValue();
                    command(prompts, entry.getKey(), new Runnable() {
                        @Override public void run() { if (input != null && writable) input.insertAtCaret(body); }
                    });
                }
            }
        }
        command(menu, "Reload Transcript", new Runnable() {
            @Override public void run() { if (transcript != null) transcript.reload(); }
        });
    }

    private static void command(Menu menu, String text, final Runnable action) {
        MenuItem item = new MenuItem(menu, SWT.PUSH);
        item.setText(text);
        item.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { action.run(); }
        });
    }

    private boolean canInterrupt() {
        return agent != null && writable && !closing && !interrupting
                && (statusActive || agent.isActive() || submissionId != null);
    }

    private void interruptAgent() {
        if (!canInterrupt()) return;
        final SessionAgent current = agent;
        interrupting = true;
        showStatus("Stopping…", true);
        current.interrupt().whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void value, final Throwable error) {
                ui(new Runnable() {
                    @Override public void run() {
                        // This frame's flag, whoever answered: a reload mid-stop must not leave
                        // Stop disabled and requests unanswered for the rest of the session.
                        interrupting = false;
                        if (agent != current) { refreshStatus(); return; }
                        if (error == null) refreshStatus();
                        else {
                            showStatus("Stop failed · " + error.getMessage(), current.isActive());
                            subapp.showError(error);
                        }
                    }
                });
            }
        });
    }

    /** Shows the saved model and effort, plus whatever catalogue has been read so far. */
    private void refreshModelControls() {
        if (modelCombo == null || modelCombo.isDisposed() || data == null) return;
        if (modelChoices == null) modelChoices = subapp.modelCatalogue(type);
        SessionConfig config = data.config();
        // Lets the transcript name the level an unpinned effort actually resolves to.
        if (projection instanceof CodexTranscript codex) codex.setModelDefaults(AgentModels.defaultEfforts(modelChoices));
        List<String> models = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (AgentModels.Choice choice : modelChoices) {
            models.add(choice.id());
            labels.add(AgentModels.display(type, choice));
        }
        fill(modelCombo, models, labels, config.model);
        if (effortCombo != null && !effortCombo.isDisposed())
            fill(effortCombo, AgentModels.efforts(type, modelChoices, config.model), null, config.effort);
        updateModelControls();
    }

    /** A newer catalogue was saved, e.g. by Refresh in another dialog; the picker shows it at once. */
    void modelCatalogueChanged(AgentType changed) {
        if (type == null || isDisposed() || UcaiSubapp.catalogueOwner(type) != UcaiSubapp.catalogueOwner(changed)) return;
        modelChoices = subapp.modelCatalogue(type);
        refreshModelControls();
    }

    private void updateModelControls() {
        boolean allowed = !modelApplying && writable && !closing && agent != null && !agent.isActive();
        if (modelCombo != null && !modelCombo.isDisposed()) modelCombo.setEnabled(allowed);
        if (effortCombo != null && !effortCombo.isDisposed()) effortCombo.setEnabled(allowed);
    }

    /** SWT has no NO_FOCUS for a Windows Combo: a click focuses it, so focus goes back once its list closes. */
    private void keepFocusOff(final Combo combo) {
        combo.addListener(SWT.FocusIn, new Listener() {
            @Override public void handleEvent(Event event) { returnFocusAfterList(combo); }
        });
    }

    private void returnFocusAfterList(final Combo combo) {
        display.timerExec(100, new Runnable() {
            @Override public void run() {
                if (combo.isDisposed() || !combo.isFocusControl()) return;
                if (combo.getListVisible()) { returnFocusAfterList(combo); return; }
                boolean moved = inputUsable() && input != null && !input.isDisposed() && input.getInputText().setFocus();
                if (!moved && tabs != null && !tabs.isDisposed()) tabs.setFocus();
            }
        });
    }

    /** Data keeps the saved values; labels, when given, are shown in their place. A saved value not listed shows as itself. */
    private void fill(Combo combo, List<String> values, List<String> labels, String selected) {
        List<String> choices = new ArrayList<>(values);
        List<String> shown = new ArrayList<>(labels == null ? values : labels);
        if (!choices.contains(selected)) { choices.add(selected); shown.add(selected); }
        combo.removeAll();
        for (int i = 0; i < choices.size(); i++)
            combo.add(choices.get(i).isEmpty() ? AgentModels.defaultLabel(type) : shown.get(i));
        combo.setData(choices);
        combo.select(Math.max(0, choices.indexOf(selected)));
        // The status bar's layout caches the combo's width; a longer name would be cut off without this.
        if (combo.getParent() != null) combo.getParent().layout(true);
    }

    @SuppressWarnings("unchecked")
    private static String selection(Combo combo) {
        List<String> values = (List<String>) combo.getData();
        int index = combo.getSelectionIndex();
        return values == null || index < 0 ? "" : values.get(index);
    }

    private void applyModelChoice() {
        if (data == null || agent == null || !writable || closing || modelApplying) return;
        final String model = selection(modelCombo);
        String chosenEffort = effortCombo == null || effortCombo.isDisposed() ? "" : selection(effortCombo);
        // Switching to a model that rules out the current effort takes that model's own default,
        // rather than storing a pair it would reject on the next turn.
        if (!AgentModels.supports(modelChoices, model, chosenEffort)) chosenEffort = "";
        final String effort = chosenEffort;
        SessionConfig config = data.config();
        if (model.equals(config.model) && effort.equals(config.effort)) return;
        if (agent.isClosed()) startAgent();
        modelApplying = true;
        updateModelControls();
        final SessionAgent current = agent;
        log.debug("Session {}: changing model to {} and effort to {}", sessionId, model, effort);
        current.setModel(model, effort).whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void value, final Throwable error) {
                ui(new Runnable() {
                    @Override public void run() {
                        modelApplying = false;
                        if (agent != current) return;
                        // A refused change must not leave the controls showing the unsaved value.
                        if (error != null) { subapp.showError(error); refreshModelControls(); }
                        else updateModelControls();
                    }
                });
            }
        });
    }

    private void showStatus(String text, boolean active) {
        boolean started = active && !statusActive;
        if (started) activityStarted = System.nanoTime();
        statusActive = active;
        statusMessage = text;
        refreshStatus();
        if (started) {
            display.timerExec(-1, statusTicker);
            display.timerExec(1000, statusTicker);
        }
    }

    private void refreshStatus() {
        if (status == null || status.isDisposed()) return;
        long seconds = Math.max(0, (System.nanoTime() - activityStarted) / 1_000_000_000L);
        status.setText(statusMessage + (statusActive ? " · " + seconds + "s" : ""));
        status.setToolTipText(statusMessage + "\nStop or Esc interrupts the current turn.");
        refreshStopButton();
        updateModelControls();
    }

    /** Cheap enough for the idle tick: nothing is touched unless the button actually changes. */
    private void refreshStopButton() {
        if (stopButton == null || stopButton.isDisposed()) return;
        boolean allowed = canInterrupt();
        String text = interrupting ? "Stopping…" : "Stop";
        if (allowed == stopButton.getEnabled() && text.equals(stopButton.getText())) return;
        stopButton.setText(text);
        stopButton.setEnabled(allowed);
        stopButton.getParent().layout(true);
    }

    private void pushChannel() {
        if (!writable || agent == null || input == null || closing) return;
        final String text = input.getText();
        if (text == null || text.isBlank()) return;
        if (!input.getAttachedFiles().isEmpty()) {
            subapp.showError(new IllegalArgumentException("Use Send for attachments. Channel pushes carry text."));
            return;
        }
        final SessionAgent current = agent;
        current.pushChannel(text).whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void value, final Throwable error) {
                ui(new Runnable() {
                    @Override public void run() {
                        if (agent != current) return;
                        if (error != null) subapp.showError(error);
                        else if (text.equals(input.getText())) input.clearAndFocus();
                    }
                });
            }
        });
    }

    private void send() {
        log.debug("Session {}: Send invoked, writable={}, closing={}, pendingSubmission={}, textLength={}, attachments={}",
                sessionId, writable, closing, submissionId, input.getText().length(), input.getAttachedFiles().size());
        if (!writable || closing || submissionId != null) {
            log.debug("Session {}: Send ignored because input is unavailable or a submission is pending", sessionId);
            return;
        }
        if (input.getText().isBlank() && input.getAttachedFiles().isEmpty()) {
            log.debug("Session {}: Send ignored because the draft is empty", sessionId);
            return;
        }
        final String text = input.getText();
        final List<Path> files = input.getAttachedFiles();
        backup.save(text);
        // A message of the user's own starts a new run of auto continues.
        autoContinueCount = 0;
        refreshAutoContinue();
        submit(text, files, draft(), "Submitting…");
    }

    /**
     * Hands a message to the agent. sentDraft is the input it came from, cleared now and restored
     * if the send fails; null for an auto continue, which leaves whatever is typed there alone.
     */
    private void submit(final String text, final List<Path> files, final JsonNode sentDraft, String statusText) {
        if (agent.isClosed()) startAgent();
        submittedDraft = sentDraft;
        submissionId = UUID.randomUUID().toString();
        final String pending = submissionId;
        log.debug("Session {}: submitting {}, agentType={}, fromInput={}", sessionId, pending, type, sentDraft != null);
        // The message leaves the input and enters the transcript now, not when the agent confirms
        // it: that waits for a launch, the journal and the pipe. Every projection shows a
        // submission as user:<id>, so the stored event replaces this item in place.
        if (sentDraft != null) input.clearAndFocus();
        showSent(pending, text, files);
        showStatus(statusText, true);
        agent.sendAsync(pending, text, files).whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void value, Throwable error) {
                log.debug("Session {}: submission {} completed, success={}", sessionId, pending, error == null);
                if (error != null) ui(new Runnable() {
                    @Override public void run() {
                        if (pending.equals(submissionId)) {
                            submissionId = null;
                            submittedDraft = null;
                            refreshStatus();
                        }
                        // Unsent text returns to the input unless something new was typed there.
                        if (sentDraft != null && input != null && !input.isDisposed() && input.getText().isEmpty()
                                && input.getAttachedFiles().isEmpty()) restoreDraft(sentDraft);
                        // The journal decides what was submitted; drop the item shown ahead of it.
                        if (transcript != null && !transcript.isDisposed()) transcript.reload();
                    }
                });
            }
        });
    }

    private void showSent(String id, String text, List<Path> files) {
        if (transcript == null || transcript.isDisposed()) return;
        StringBuilder shown = new StringBuilder(text);
        for (Path file : files) shown.append(shown.isEmpty() ? "" : "\n").append("[Attachment] ").append(file);
        transcript.showNow("user:" + id, new com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Entry(
                com.sodol.japp.subapps.headless_rider.CcTranscriptReader.Kind.USER, shown.toString(), null, null, false,
                com.sodol.ucai.session.TranscriptMeta.time(java.time.Instant.now())));
    }

    /**
     * A new session sends its initial prompt by itself, as HR's terminal Codex does by passing it
     * as the launch argument. The absent native thread plus a draft still holding exactly the
     * configured prompt is what identifies a first open: once sent, the thread exists, so reopening
     * history never repeats it and an acknowledged-but-uncertain submission is not replayed.
     */
    private void sendInitialPrompt() {
        if (initialPromptSent || data == null || !writable || closing || submissionId != null) return;
        if (data.nativeId() != null || input == null || input.isDisposed()) return;
        String prompt = data.config().initialPrompt;
        if (prompt.isBlank() || !prompt.equals(input.getText()) || !input.getAttachedFiles().isEmpty()) return;
        initialPromptSent = true;
        log.debug("Session {}: sending the initial prompt on first open", sessionId);
        send();
    }

    public void editSettings() {
        if (data == null || !writable || closing) return;
        if (settingsDialog != null && !settingsDialog.isDisposed()) { settingsDialog.getShell().forceActive(); return; }
        if (agent.isActive()) { subapp.showError(new IllegalStateException("Interrupt the turn or wait for " + type.label + " before editing settings.")); return; }
        if (agent.isClosed()) startAgent();
        final long revision = data.revision();
        settingsDialog = new SessionSettingsDialog(getShell(), "Session Settings — " + data.session().label(),
                data.session().name(), data.session().workingDirectory(), data.config(), data.config().systemPrompts.isEmpty() ? subapp.catalog().systemPrompts : data.config().systemPrompts,
                false, new SessionSettingsDialog.SaveAction() {
                    @Override public void save(SessionSettingsDialog dialog) {
                        try {
                            SessionConfig config = dialog.readConfig();
                            dialog.setBusy(true);
                            agent.saveConfig(config, revision).whenComplete(new BiConsumer<Void, Throwable>() {
                                @Override public void accept(Void value, Throwable error) {
                                    ui(new Runnable() {
                                        @Override public void run() {
                                            if (dialog.isDisposed()) return;
                                            if (error == null) dialog.saved();
                                            else dialog.setBusy(false);
                                        }
                                    });
                                }
                            });
                        } catch (Exception error) { dialog.failed(error.getMessage()); }
                    }
                });
        settingsDialog.useModelCatalogue(new SessionSettingsDialog.CatalogueSource() {
            @Override public List<AgentModels.Choice> catalogue(AgentType agent) { return subapp.modelCatalogue(agent); }
        }, new SessionSettingsDialog.ModelSource() {
            @Override public void models(AgentType requested, final Consumer<List<AgentModels.Choice>> done,
                                         final Consumer<String> failed) {
                listModels(requested, done, failed);
            }
        });
        settingsDialog.open();
    }

    /** Reads the agent's catalogue for the settings dialog; the result also feeds the inline picker. */
    private void listModels(AgentType requested, final Consumer<List<AgentModels.Choice>> done,
                            final Consumer<String> failed) {
        final SessionAgent current = agent;
        if (current == null || requested != type) { failed.accept("This session has no running agent."); return; }
        final java.util.concurrent.atomic.AtomicReference<JsonNode> received = new java.util.concurrent.atomic.AtomicReference<>();
        current.models(new Consumer<JsonNode>() {
            @Override public void accept(JsonNode value) { received.set(value); }
        }).whenComplete(new BiConsumer<Void, Throwable>() {
            @Override public void accept(Void value, final Throwable error) {
                ui(new Runnable() {
                    @Override public void run() {
                        if (error != null) { failed.accept(rootMessage(error)); return; }
                        modelChoices = AgentModels.parse(type, received.get());
                        subapp.saveModelCatalogue(type, received.get());
                        refreshModelControls();
                        // Footers were rendered before the defaults were known, so redraw them once.
                        if (transcript != null && !transcript.isDisposed()) transcript.reload();
                        done.accept(modelChoices);
                    }
                });
            }
        });
    }

    /** Best effort: a missing catalogue only means the pickers keep their seeded list. */
    private void readCatalogue() {
        listModels(type, new Consumer<List<AgentModels.Choice>>() {
            @Override public void accept(List<AgentModels.Choice> choices) { }
        }, new Consumer<String>() {
            @Override public void accept(String error) {
                log.debug("Session {}: model catalogue unavailable: {}", sessionId, error);
            }
        });
    }

    private static String rootMessage(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
    }

    private void restoreDraft(JsonNode draft) {
        input.setText(draft.path("text").asText());
        List<Path> paths = new ArrayList<>();
        for (JsonNode path : draft.path("files")) paths.add(Path.of(path.asText()));
        input.setAttachedFiles(paths);
        lastDraft = draft.deepCopy();
    }

    private ObjectNode draft() {
        ObjectNode draft = CodexAgent.emptyDraft();
        if (input == null || input.isDisposed()) return data == null ? draft : (ObjectNode) data.draft().deepCopy();
        draft.put("text", input.getText());
        for (Path path : input.getAttachedFiles()) draft.withArray("files").add(path.toString());
        return draft;
    }

    private void draftTick() {
        if (isDisposed()) return;
        if (closing) { display.timerExec(2000, this::draftTick); return; }
        if (writable && !draftSaving && submissionId == null) {
            final ObjectNode current = draft();
            if (!current.equals(lastDraft)) {
                if (agent.isClosed()) startAgent();
                draftSaving = true;
                agent.saveDraft(current, new Consumer<Boolean>() {
                    @Override public void accept(final Boolean saved) {
                        ui(new Runnable() {
                            @Override public void run() {
                                draftSaving = false;
                                if (saved) lastDraft = current;
                            }
                        });
                    }
                });
            }
        }
        display.timerExec(2000, this::draftTick);
    }

    private void showNextRequest() {
        if (closing || interrupting || isDisposed() || requestDialog != null && !requestDialog.isDisposed()) return;
        while (!pendingRequests.isEmpty()) {
            final JsonNode request = pendingRequests.removeFirst();
            if (!agent.hasPendingRequest(request.path("id"))) continue;
            requestDialog = new AgentRequestDialog(getShell(), request, new Consumer<JsonNode>() {
                @Override public void accept(JsonNode response) {
                    agent.answer(request.path("id"), response).whenComplete(new BiConsumer<Void, Throwable>() {
                        @Override public void accept(Void value, Throwable error) {
                            ui(new Runnable() {
                                @Override public void run() {
                                    if (error != null && agent.hasPendingRequest(request.path("id")))
                                        pendingRequests.addFirst(request);
                                    showNextRequest();
                                }
                            });
                        }
                    });
                }
            }, this::interruptAgent);
            requestDialog.open();
            return;
        }
    }

    public void metadata(Session session) {
        if (data == null || !session.id().equals(id())) return;
        data = data.withSession(session);
        writable = writable && !session.effectiveArchived();
        if (input != null) input.setEnabled(inputUsable());
        updateDetails();
    }

    private void updateDetails() {
        if (data == null) return;
        Session session = data.session();
        var project = subapp.catalog().projects.get(session.projectId());
        caption = (project == null ? "" : project.name + " ") + session.label();
        updateTabText();
        SessionConfig config = data.config();
        String model = config instanceof QwenConfig qwen ? qwen.effectiveModel()
                : config instanceof AnthropicConfig anthropic ? anthropic.effectiveModel()
                : config.model.isBlank() ? type.label + " default" : config.model;
        String permissions = switch (config) {
            case CodexConfig codex -> "Sandbox: " + codex.sandbox + "\nApprovals: " + codex.approvalPolicy;
            case CodexTerminalConfig terminal -> "Sandbox: " + terminal.sandbox + "\nApprovals: " + terminal.approvalPolicy;
            case ClaudeConfig claude -> "Permissions: " + (claude.permissionMode.isBlank() ? "Claude default" : claude.permissionMode);
            case QwenConfig qwen -> "Tool approvals: " + (qwen.autoApproveMcpTools ? "Pre-approved" : "Ask for each tool");
            case AnthropicConfig anthropic -> "Tool approvals: " + (anthropic.autoApproveMcpTools ? "Pre-approved" : "Ask for each tool");
            default -> throw new IllegalStateException("Unsupported session configuration.");
        };
        String conversation = type.isApi() ? "Saved in UCAI (the " + type.label + " keeps no conversation)"
                : data.nativeId() == null ? "(Not started)" : data.nativeId();
        header.setText(session.label() + "   " + type.label + "   " + session.workingDirectory() + "   " + model);
        header.setToolTipText("Right-click for session commands.");
        boolean api = type.isApi();
        if (properties != null) properties.setText("AI: " + session.ai() + "\nAgent: " + session.agentType()
                + "\nSession: " + session.id() + "\nNative conversation: " + conversation
                + "\nWorking directory: " + session.workingDirectory() + "\nModel: " + model
                + (type == AgentType.QWEN ? "" : "\nReasoning: " + (config.effort.isBlank() ? type.label + " default" : config.effort))
                + "\n" + permissions
                + "\n\nProject instructions\n" + config.instructions + "\n\nSystem prompt\n" + config.systemPrompt
                + "\n\nInitial prompt\n" + config.initialPrompt
                + "\n\nAdditional MCP directories\n" + String.join("\n", config.mcpDirectories)
                + (api ? "\n" : "\n\nAgent home: " + homeDescription(config))
                + "\nSystem prompt mode: " + config.systemPromptMode
                + "\nHR MCP tools: " + (!config.mcpEnabled ? "Off" : config.developmentTools ? "Development tools" : "Read tools")
                + (api ? " (run in process by UCAI)" : "\nMCP port: " + (config.mcpPort == 0 ? "Automatic" : config.mcpPort))
                + "\nMCP tool pre-approval: " + config.autoApproveMcpTools
                + "\nDesktop MCP integration: " + config.mcpDesktopTools
                + (api ? "" : "\nBuilt-in shell tools disabled: " + config.disableShellTools)
                + nativePolicy(config));
        refreshModelControls();
        refreshAutoContinue();
    }

    private String homeDescription(SessionConfig config) {
        try {
            String source = config.agentHome == null ? "application settings" : config.agentHome.isEmpty() ? "native environment" : "session override";
            return subapp.agentHomes().effective(type, config.agentHome) + " (" + source + ")";
        } catch (IllegalArgumentException error) { return error.getMessage(); }
    }

    private String nativePolicy(SessionConfig config) {
        if (config instanceof CodexConfig codex)
            return "\nBuilt-in web search: " + (codex.webSearch.isEmpty() ? "Codex default" : codex.webSearch);
        if (config instanceof CodexTerminalConfig terminal) {
            CodexTerminalStore.Data stored = data instanceof CodexTerminalStore.Data value ? value : null;
            return "\nLaunch command: " + terminal.command(data.nativeId(), null)
                    + "\nStored conversation: " + (stored == null ? "unknown"
                            : stored.rolloutFile() == null ? "(no Codex rollout adopted yet)"
                            : stored.rolloutFile() + " · " + stored.rolloutOffset() + " bytes copied");
        }
        if (config instanceof QwenConfig qwen)
            return "\nBase URL: " + (qwen.baseUrl == null || qwen.baseUrl.isBlank()
                        ? subapp.qwenSettings().baseUrl + " (application setting)" : qwen.baseUrl)
                    + "\nAPI key file: " + subapp.qwenSettings().keyFile()
                    + "\nThinking: " + (qwen.enableThinking ? "On" + (qwen.thinkingBudget > 0 ? ", budget " + qwen.thinkingBudget : "") : "Off")
                    + "\nTemperature: " + (qwen.temperature == null ? "Model default" : qwen.temperature)
                    + "\nMax output tokens: " + (qwen.maxTokens == 0 ? "Model maximum (not sent)" : qwen.maxTokens)
                    + "\nMax model rounds per turn: " + qwen.maxToolRounds
                    + "\nContext window: " + (qwen.contextWindow == 0 ? "Unknown (tokens used are shown without a percentage)" : qwen.contextWindow)
                    + "\nParallel tool calls: " + qwen.parallelToolCalls;
        if (config instanceof AnthropicConfig anthropic) {
            var thinking = anthropic.thinkingOptions();
            return "\nBase URL: " + (anthropic.baseUrl == null || anthropic.baseUrl.isBlank()
                        ? subapp.anthropicSettings().baseUrl + " (application setting)" : anthropic.baseUrl)
                    + "\nAPI key file: " + subapp.anthropicSettings().keyFile()
                    + "\nThinking: " + (thinking == null ? "Model default (not sent)" : thinking.toString())
                    + "\nTemperature: " + (anthropic.temperature == null ? "Model default" : anthropic.temperature)
                    + "\nMax output tokens: " + (anthropic.maxTokens == 0 ? "Model maximum (looked up from the API)" : anthropic.maxTokens)
                    + "\nMax model rounds per turn: " + anthropic.maxToolRounds
                    + "\nContext window: " + (anthropic.contextWindow == 0 ? "Unknown (tokens used are shown without a percentage)" : anthropic.contextWindow)
                    + "\nParallel tool calls: " + anthropic.parallelToolCalls
                    + "\nPrompt caching: " + anthropic.promptCaching
                    + "\nBeta headers: " + (anthropic.betaHeaders.isEmpty() ? "(none)" : String.join(", ", anthropic.betaHeaders));
        }
        ClaudeConfig claude = (ClaudeConfig) config;
        return "\nBuilt-in tools: " + (claude.tools == null ? "CLI defaults" : claude.tools.isEmpty() ? "None" : String.join(", ", claude.tools))
                + "\nSelected built-in tool pre-approval: " + claude.autoApproveSelectedTools
                + "\nAllowed tools: " + claude.effectiveAllowedTools()
                + "\nExplicit disallowed tools: " + claude.disallowedTools
                + "\nStrict MCP configuration: " + claude.strictMcpConfig
                + "\nClaude channel: " + claude.usesChannel(subapp.claudeChannelServer())
                + "\nNative debug logging: " + claude.debug
                + "\nNative additional directories: " + String.join(", ", claude.additionalDirectories)
                + "\nNative Read for images: " + claude.nativeReadSummary();
    }

    @Override public boolean acceptsSnippets() { return writable && input != null; }
    @Override public void insertSnippet(String text) { if (acceptsSnippets()) input.insertAtCaret(text); }
    @Override public void onFrameStateChanged(FrameStateTransition transition) {
        debugLayout("frame state changed");
        if (transition.becameVisible() && trackedFiles != null) {
            trackedFiles.refresh();
            transcriptSplit.refresh();
            if (tabs.getSelectionIndex() == 0) transcript.onRevealed();
            if (tabs.getSelection().getControl() == rawMessages) rawMessages.onRevealed();
            if (observer != null && tabs.getSelection().getControl() == observer) observer.onRevealed();
        }
        if (transition.becameHidden() && SnippetsFrame.getSnippetTarget() == this) SnippetsFrame.registerSnippetTarget(null);
    }

    @Override public void onAppConfigChanged() {
        if (header != null && !header.isDisposed()) updateDetails();
        // Re-reads the monospaced font and re-syncs the PTY to the new cell metrics, as HR does.
        if (terminal != null && !terminal.isDisposed()) terminal.onAppConfigChanged();
        if (transcript != null && !transcript.isDisposed()) transcript.onAppConfigChanged();
        if (rawMessages != null && !rawMessages.isDisposed()) rawMessages.onAppConfigChanged();
        if (observer != null && !observer.isDisposed()) observer.onAppConfigChanged();
    }

    @Override public ObjectNode getPersistenceSuffix() {
        if (sash != null && !sash.isDisposed()) {
            int[] weights = sash.getWeights();
            transcriptWeight = weights[0];
            inputWeight = weights[1];
        }
        if (transcriptSplit != null) transcriptSplit.captureWeights();
        if (tabs != null && !tabs.isDisposed()) selectedTab = tabs.getSelectionIndex();
        return super.getPersistenceSuffix();
    }

    /**
     * App exit never waits on the agent: the close is started and the answer follows 10ms later, so
     * a turn that will not settle, or a save blocked on the database, can neither stall the exit
     * walk nor veto it. Nothing the user typed rides on that close: the journal is flushed per
     * event and the draft text is backed up locally here.
     */
    @Override public void prepareForExit(final Consumer<Boolean> callback) {
        if (backup != null && input != null && !input.isDisposed()) backup.save(input.getText());
        if (agent != null && !closing) {
            closing = true;
            agent.close(input == null || input.isDisposed() ? null : draft(), new Consumer<Boolean>() {
                @Override public void accept(Boolean saved) {
                    ui(new Runnable() {
                        @Override public void run() { closing = false; refreshStatus(); }
                    });
                }
            });
        }
        display.timerExec(10, new Runnable() {
            @Override public void run() { callback.accept(true); }
        });
    }
    @Override public void close() { handleCloseRequest(); }
    @Override public void handleCloseRequest() { closeAfterSaving(null); }

    /** Also used before deleting a session; a failed save leaves its chat and data intact. */
    void closeAfterSaving(final Consumer<Boolean> callback) {
        finish(new Consumer<Boolean>() {
            @Override public void accept(Boolean allowed) {
                if (allowed) SessionChatFrame.super.close();
                if (callback != null) callback.accept(allowed);
            }
        });
    }

    private void finish(final Consumer<Boolean> callback) {
        if (submissionId != null) {
            subapp.showError(new IllegalStateException("Wait for the pending submission to finish before closing."));
            callback.accept(false);
            return;
        }
        if (settingsDialog != null && !settingsDialog.isDisposed()) {
            settingsDialog.getShell().forceActive();
            callback.accept(false);
            return;
        }
        if (closing) { callback.accept(false); return; }
        if (agent == null) { callback.accept(true); return; }
        // prepareForExit may already have closed this agent before another frame vetoed app exit.
        if (agent.isClosed() && writable) startAgent();
        closing = true;
        refreshStatus();
        if (backup != null && input != null) backup.save(input.getText());
        if (input != null) input.setEnabled(false);
        agent.close(input == null ? null : draft(), new Consumer<Boolean>() {
            @Override public void accept(final Boolean saved) {
                ui(new Runnable() {
                    @Override public void run() {
                        closing = false;
                        refreshStatus();
                        if (input != null) input.setEnabled(inputUsable());
                        if (saved && observer != null && !observer.isDisposed()) observer.stop();
                        callback.accept(saved);
                    }
                });
            }
        });
    }

    @Override public void dispose() {
        if (isDisposed()) return;
        log.debug("Session {}: disposing chat, agentType={}", sessionId, type);
        display.timerExec(-1, statusTicker);
        if (escapeListener != null) display.removeFilter(SWT.KeyDown, escapeListener);
        if (backup != null) backup.stop();
        if (follower != null) {
            // Stop polling, then one last read so entries written just before closing are saved.
            follower.stop();
            follower.drain();
            follower = null;
        }
        if (terminal != null && !terminal.isDisposed()) terminal.stop();
        if (transcript != null && !transcript.isDisposed()) transcript.stopPolling();
        if (rawMessages != null && !rawMessages.isDisposed()) rawMessages.stopPolling();
        if (observer != null && !observer.isDisposed()) observer.stop();
        if (requestDialog != null) requestDialog.dismiss();
        if (settingsDialog != null && !settingsDialog.isDisposed()) settingsDialog.getShell().dispose();
        if (SnippetsFrame.getSnippetTarget() == this) SnippetsFrame.registerSnippetTarget(null);
        if (agent != null && !agent.isClosed()) agent.close(input == null ? null : draft(), new Consumer<Boolean>() {
            @Override public void accept(Boolean saved) { }
        });
        super.dispose();
    }

    private void ui(final Runnable action) {
        if (display.isDisposed()) return;
        display.asyncExec(new Runnable() {
            @Override public void run() {
                if (isDisposed()) { log.debug("Session {}: discarded callback after frame disposal", sessionId); return; }
                try { action.run(); }
                catch (RuntimeException | Error error) {
                    log.error("Session {}: chat UI callback failed", sessionId, error);
                    throw error;
                }
            }
        });
    }

    private final class AgentListener implements SessionAgent.Listener {
        private final List<com.sodol.japp.core.McpToolContributor> contributors =
                List.copyOf(subapp.getApp().findSubapps(com.sodol.japp.core.McpToolContributor.class));

        @Override public void registerMcpTools(com.sodol.dscw.mcp.generic.McpContext context,
                                               com.sodol.infra.SandboxRegistryRealPaths registry,
                                               boolean developmentTools) {
            if (display.isDisposed()) throw new IllegalStateException("The session display is closed.");
            display.syncExec(new Runnable() {
                @Override public void run() {
                    if (isDisposed()) throw new IllegalStateException("The session frame is closed.");
                    if (developmentTools) context.addTool(new Supplier<com.sodol.dscw.mcp.tools.McpTool>() {
                        @Override public com.sodol.dscw.mcp.tools.McpTool get() {
                            return new com.sodol.japp.subapps.headless_rider.PermissionPromptTool(display);
                        }
                    }, com.sodol.japp.subapps.headless_rider.PermissionPromptTool.schema());
                    // Listed whatever the box shows: the tool list is fixed when the agent starts.
                    context.addTool(new Supplier<com.sodol.dscw.mcp.tools.McpTool>() {
                        @Override public com.sodol.dscw.mcp.tools.McpTool get() {
                            return new TaskCompleteTool(SessionChatFrame.this::taskComplete);
                        }
                    }, TaskCompleteTool.schema());
                    for (com.sodol.japp.core.McpToolContributor contributor : contributors)
                        contributor.registerMcpTools(context, registry, "ucai:" + sessionId);
                }
            });
        }
        @Override public void loaded(final SessionData loaded, final boolean canWrite) {
            ui(new Runnable() {
                @Override public void run() {
                    log.debug("Session {}: history loaded, agentType={}, canWrite={}, archived={}, nativeIdPresent={}, revision={}, draftLength={}, attachments={}",
                            sessionId, type, canWrite, loaded.session().archived(), loaded.nativeId() != null, loaded.revision(),
                            loaded.draft().path("text").asText().length(), loaded.draft().path("files").size());
                    data = loaded;
                    writable = canWrite && !loaded.session().effectiveArchived();
                    if (input == null) buildChat();
                    input.setEnabled(inputUsable() && !closing);
                    updateDetails();
                    refreshStatus();
                    sendInitialPrompt();
                }
            });
        }
        @Override public void status(final String text, final boolean active) {
            log.debug("Session {}: status={}, active={}", sessionId, text, active);
            ui(new Runnable() {
                @Override public void run() {
                    showStatus(interrupting && active ? "Stopping…" : text, active);
                    if (!active && text != null && text.startsWith(SessionAgent.TURN_COMPLETED)) autoContinueAfterTurn();
                }
            });
        }
        @Override public void request(final JsonNode request) {
            ui(new Runnable() {
                @Override public void run() { pendingRequests.add(request); showNextRequest(); }
            });
        }
        @Override public void resolved(final JsonNode id) {
            ui(new Runnable() {
                @Override public void run() {
                    if (requestDialog != null && requestDialog.id().equals(id)) requestDialog.dismiss();
                    showNextRequest();
                }
            });
        }
        @Override public void sent(final String id) {
            log.debug("Session {}: submission acknowledged, submission={}", sessionId, id);
            ui(new Runnable() {
                @Override public void run() {
                    if (id.equals(submissionId)) {
                        // send() already cleared the input and an auto continue never used it, so
                        // anything there now is a draft still to be saved.
                        lastDraft = CodexAgent.emptyDraft();
                        submissionId = null;
                        submittedDraft = null;
                        refreshStatus();
                    }
                    // A submission proves the agent is running, so reading the catalogue here
                    // costs no extra launch and never happens merely from opening history.
                    // Once per run, not once ever: a saved list misses models released since.
                    if (!catalogueRequested && !subapp.modelCatalogueRead(type)) {
                        catalogueRequested = true;
                        readCatalogue();
                    }
                }
            });
        }
        @Override public void failure(final String message) {
            ui(new Runnable() {
                @Override public void run() {
                    log.warn("Session {}: agent failure, chatBuilt={}, writable={}", sessionId, input != null, writable);
                    if (settingsDialog != null && !settingsDialog.isDisposed()) settingsDialog.failed(message);
                    else subapp.showError(new IllegalStateException(message));
                    if (input == null) header.setText("Session could not be opened. Right-click to retry.");
                }
            });
        }
    }
}
