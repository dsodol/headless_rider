package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.dscw.mcp.generic.McpBackendSettingsCfg;
import com.sodol.dscw.mcp.generic.McpContext;
import com.sodol.infra.SandboxRegistryRealPaths;
import com.sodol.japp.core.*;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_Label;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.japp.ui.ToolbarButton;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.swt.widgets.Menu;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class HeadlessRiderSubapp extends Subapp implements DS_SingleRowCfg, SessionNotifier, McpSessionProvider {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, HeadlessRiderFrame> openFrames = new HashMap<>();
    private final Map<String, ClaudeCodeUiFrame> openCcFrames = new HashMap<>();

    private static final String CHATS_DIR = "data_runtime/headless_rider_chats";

    @DS_ORM protected int mcpPort = 8200;
    @DS_ORM protected int addinPort = 8210;
    @DS_ORM protected String addinStaticDir = "src_word_addin/HeadlessRider";

    // When enabled, spawned `claude` processes get CLAUDE_CONFIG_DIR pointed at
    // claudeDataDir (isolates HR's Claude Code state from the user's ~/.claude).
    @DS_ORM @DS_Label("Use custom Claude Code data dir") protected boolean useClaudeDataDir = false;
    @DS_ORM @DS_Label("Claude Code data dir (CLAUDE_CONFIG_DIR)") protected Path claudeDataDir;

    // Where HR keeps its own chat database (session files + index.json). Blank = the
    // default CHATS_DIR (relative to the working dir). Snapshotted at startup into
    // chatsDirResolved, so a change takes effect only on restart; existing chats are
    // not auto-migrated.
    @DS_ORM @DS_Label("HR data/storage dir (blank = default; restart to apply)") protected Path hrDataDir;

    private static final String PROMPTS_FILE = "data/headless_rider_system_prompts.json";

    private ToolbarButton toolbarButton;
    private MenuItem menuItem;
    private MenuItem removeDirMenuItem;
    private MenuItem editPromptsMenuItem;
    private SessionIndex sessionIndex;
    // The HR storage dir resolved once at startup (the live source of truth for this run).
    private Path chatsDirResolved;
    private SessionListFrame sessionListFrame;
    private HrMcpServerBackend mcpServer;
    private final ChannelHub channelHub = new ChannelHub();
    private SystemPromptLibrary promptLibrary;
    private AddinHttpsServer addinServer;

    public HeadlessRiderSubapp(App app) {
        super(app);
        sessionListFrame = new SessionListFrame(this);
    }

    /**
     * Environment overrides for spawned {@code claude} processes — currently the
     * Claude Code data dir via CLAUDE_CONFIG_DIR. Returns null when the feature is
     * toggled off or no dir is set, in which case spawns inherit HR's environment
     * (the default ~/.claude). Applies to both the headless and interactive paths.
     */
    public Map<String, String> claudeEnvOverride() {
        Path dir = resolvedClaudeDataDir();
        if (dir == null) {
            return null;
        }
        try {
            Files.createDirectories(dir);
        } catch (Exception e) {
            log.warn("Could not create Claude Code data dir {}: {}", dir, e.toString());
        }
        return Map.of("CLAUDE_CONFIG_DIR", dir.toString());
    }

    /** The configured Claude Code data dir when the feature is on, else null. Pure — no side effects. */
    public Path resolvedClaudeDataDir() {
        if (useClaudeDataDir && claudeDataDir != null && !claudeDataDir.toString().isBlank()) {
            return claudeDataDir;
        }
        return null;
    }

    /**
     * Where HR keeps its chat database (session files + index.json) — the single source
     * of truth for the storage location this run. Returns the value snapshotted at
     * startup (see {@link #initSubapp()}), so changing the setting takes effect only on
     * restart and every consumer (index, frames, cleanup) stays on one consistent dir.
     * Falls back to a live resolve if called before init (shouldn't happen in practice).
     */
    public Path getChatsDir() {
        return chatsDirResolved != null ? chatsDirResolved : resolveChatsDir();
    }

    /**
     * Compute the HR storage dir from the current setting: an absolute configured value
     * is used as-is; a relative one is resolved against the working dir; blank falls back
     * to the default CHATS_DIR. Pure — no side effects.
     */
    private Path resolveChatsDir() {
        if (hrDataDir != null && !hrDataDir.toString().isBlank()) {
            return hrDataDir.isAbsolute()
                    ? hrDataDir
                    : app.getWorkingDirectory().resolve(hrDataDir);
        }
        return app.getWorkingDirectory().resolve(CHATS_DIR);
    }

    /** Human-readable Claude Code data dir for the session Properties tab. */
    public String claudeDataDirLabel() {
        Path dir = resolvedClaudeDataDir();
        return dir != null ? dir.toString() : "(default - Claude Code's ~/.claude)";
    }

    @Override
    public void initSubapp() {
        loadCfg();

        // Snapshot the HR storage dir once; getChatsDir() returns this for the whole run.
        chatsDirResolved = resolveChatsDir();

        promptLibrary = SystemPromptLibrary.load(app.getWorkingDirectory().resolve(PROMPTS_FILE));

        Path chatsDir = getChatsDir();
        sessionIndex = new SessionIndex(chatsDir);
        sessionIndex.load();
        sessionListFrame.refresh();

        startMcpServer();
        startAddinServer();

        createToolbarButton();
        createMenuItem();
        log.debug("HeadlessRiderSubapp initialized");
    }

    private void startMcpServer() {
        McpBackendSettingsCfg settings = new McpBackendSettingsCfg() {
            @Override
            public int getMcpPort() { return HeadlessRiderSubapp.this.mcpPort; }
            @Override
            public boolean isStandaloneMode() { return true; }
            @Override
            public boolean isAuthEnabled() { return false; }
        };

        mcpServer = new HrMcpServerBackend(settings, "HeadlessRiderMcp", "1.0.0",
                "MCP server for HeadlessRider chat sessions");
        try {
            mcpServer.start();
            log.info("MCP server started on port {}", mcpPort);
        } catch (Exception e) {
            log.error("Failed to start MCP server on port {}", mcpPort, e);
        }
    }

    private void startAddinServer() {
        Path staticDir = app.getWorkingDirectory().resolve(addinStaticDir);
        Path keystorePath = app.getWorkingDirectory().resolve("data/addin_keystore.p12");

        addinServer = new AddinHttpsServer(this, addinPort, staticDir, keystorePath);
        try {
            addinServer.start();
            log.info("Add-in HTTPS server started on port {}", addinPort);
        } catch (Exception e) {
            log.error("Failed to start add-in HTTPS server on port {}", addinPort, e);
        }
    }

    /**
     * Create an MCP context for a session with its own sandbox roots.
     */
    public void createSessionContext(String sessionId, String workingDir, List<String> additionalDirs) {
        if (mcpServer == null) return;

        List<String> allRoots = new ArrayList<>();
        allRoots.add(workingDir);
        if (additionalDirs != null) {
            for (String dir : additionalDirs) {
                if (!allRoots.contains(dir)) {
                    allRoots.add(dir);
                }
            }
        }

        SandboxRegistryRealPaths registry = new SandboxRegistryRealPaths(
                workingDir, allRoots.toArray(new String[0]));

        McpContext ctx = mcpServer.getOrCreateContext(sessionId);
        HeadlessRiderTools.registerTools(ctx, registry, app.getDisplay());
        for (McpToolContributor contributor : app.findSubapps(McpToolContributor.class)) {
            contributor.registerMcpTools(ctx, registry, "headless_rider:" + sessionId);
        }

        // Mount the per-session channel poll endpoint (/<uuid>/channel) on the same
        // HTTP server. Harmless for HR-frame sessions (nothing polls it); used by the
        // CC UI frame's hr-channel stdio server to drain app->CC pushes.
        // Remove first: HttpServer.createContext throws on a duplicate path, and this
        // method is re-entered when MCP dirs change or a closed session is reopened.
        mcpServer.removeChannelEndpoint(sessionId);
        mcpServer.registerChannelEndpoint(sessionId, channelHub.handlerFor(sessionId));

        log.info("Created MCP context for session {} with {} roots", sessionId, allRoots.size());
    }

    /**
     * Remove the MCP context for a closed session.
     */
    public void removeSessionContext(String sessionId) {
        if (mcpServer != null) {
            mcpServer.removeChannelEndpoint(sessionId);
        }
        channelHub.removeSession(sessionId);
        // McpServerStandalone doesn't expose context removal directly,
        // but the context will be garbage-collected when the server stops.
        // For now, just log.
        log.info("Session {} closed, MCP context will be cleaned up on shutdown", sessionId);
    }

    public SystemPromptLibrary getPromptLibrary() {
        return promptLibrary;
    }

    public int getMcpPort() {
        return mcpPort;
    }

    public SessionIndex getSessionIndex() {
        return sessionIndex;
    }

    private void createToolbarButton() {
        toolbarButton = app.getToolbar().getSubappsSection().addButton(
                "HR",
                "New Chat",
                this::createNew
        );
    }

    private void createMenuItem() {
        Menu newMenu = app.getMenu().getNewMenu();
        menuItem = new MenuItem(newMenu, SWT.PUSH);
        menuItem.setText("&Chat");
        menuItem.addListener(SWT.Selection, e -> createNew());

        Menu fileMenu = app.getMenu().getFileMenu();
        removeDirMenuItem = new MenuItem(fileMenu, SWT.PUSH);
        removeDirMenuItem.setText("Remove Directory from Chat DB...");
        removeDirMenuItem.addListener(SWT.Selection, e -> showRemoveDirectoryDialog());

        editPromptsMenuItem = new MenuItem(fileMenu, SWT.PUSH);
        editPromptsMenuItem.setText("Edit System Prompts...");
        editPromptsMenuItem.addListener(SWT.Selection, e -> showEditPromptsDialog());
    }

    private void showEditPromptsDialog() {
        if (promptLibrary == null) return;

        PromptLibraryDialog dialog = new PromptLibraryDialog(app.getShell(), promptLibrary.getPrompts(),
                "System Prompts", "System Prompt");
        if (!dialog.open()) return;

        promptLibrary.getPrompts().clear();
        promptLibrary.getPrompts().putAll(dialog.getResult());
        promptLibrary.save(app.getWorkingDirectory().resolve(PROMPTS_FILE));

        if (sessionIndex != null && !dialog.getRenames().isEmpty()) {
            int touched = 0;
            for (Map.Entry<String, String> rename : dialog.getRenames().entrySet()) {
                touched += sessionIndex.renameDefaultPrompt(rename.getKey(), rename.getValue());
            }
            // Drop default-prompt references for any names that no longer exist
            // (covers deletes — names absent from result map have no "rename" record).
            for (ProjectEntry p : sessionIndex.getProjects()) {
                if (p.defaultPromptName != null && !promptLibrary.getPrompts().containsKey(p.defaultPromptName)) {
                    p.defaultPromptName = null;
                    touched++;
                }
            }
            if (touched > 0) sessionIndex.save();
        }

        log.info("System prompt library saved ({} entries, {} renames)",
                promptLibrary.getPrompts().size(), dialog.getRenames().size());
    }

    private void showRemoveDirectoryDialog() {
        if (sessionIndex == null) return;

        java.util.Set<String> dirs = sessionIndex.getKnownDirectories();
        if (dirs.isEmpty()) {
            org.eclipse.swt.widgets.MessageBox empty = new org.eclipse.swt.widgets.MessageBox(
                    app.getShell(), SWT.ICON_INFORMATION | SWT.OK);
            empty.setText("Remove Directory");
            empty.setMessage("No directories in chat database.");
            empty.open();
            return;
        }

        // Directory chooser dialog
        org.eclipse.swt.widgets.Shell dlg = new org.eclipse.swt.widgets.Shell(
                app.getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        dlg.setText("Remove Directory from Chat DB");
        dlg.setLayout(new org.eclipse.swt.layout.GridLayout(1, false));

        org.eclipse.swt.widgets.Label label = new org.eclipse.swt.widgets.Label(dlg, SWT.NONE);
        label.setText("Select directory to remove:");

        org.eclipse.swt.widgets.List listWidget = new org.eclipse.swt.widgets.List(
                dlg, SWT.BORDER | SWT.SINGLE | SWT.V_SCROLL);
        listWidget.setLayoutData(new org.eclipse.swt.layout.GridData(
                SWT.FILL, SWT.FILL, true, true));

        java.util.List<String> dirList = new ArrayList<>(dirs);
        for (String dir : dirList) {
            int count = sessionIndex.countSessionsForDirectory(dir);
            listWidget.add(dir + "  (" + count + " session" + (count == 1 ? "" : "s") + ")");
        }

        org.eclipse.swt.widgets.Composite buttonBar = new org.eclipse.swt.widgets.Composite(dlg, SWT.NONE);
        buttonBar.setLayout(new org.eclipse.swt.layout.GridLayout(2, true));
        buttonBar.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.RIGHT, SWT.CENTER, false, false));

        org.eclipse.swt.widgets.Button okBtn = new org.eclipse.swt.widgets.Button(buttonBar, SWT.PUSH);
        okBtn.setText("Remove");
        okBtn.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.FILL, SWT.CENTER, true, false));

        org.eclipse.swt.widgets.Button cancelBtn = new org.eclipse.swt.widgets.Button(buttonBar, SWT.PUSH);
        cancelBtn.setText("Cancel");
        cancelBtn.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.FILL, SWT.CENTER, true, false));
        cancelBtn.addListener(SWT.Selection, ev -> dlg.dispose());

        final String[] selectedDir = {null};
        okBtn.addListener(SWT.Selection, ev -> {
            int sel = listWidget.getSelectionIndex();
            if (sel >= 0 && sel < dirList.size()) {
                selectedDir[0] = dirList.get(sel);
            }
            dlg.dispose();
        });

        dlg.setDefaultButton(okBtn);
        dlg.pack();
        dlg.setMinimumSize(400, 300);
        if (dlg.getSize().x < 400) dlg.setSize(400, dlg.getSize().y);
        if (dlg.getSize().y < 300) dlg.setSize(dlg.getSize().x, 300);

        var parentBounds = app.getShell().getBounds();
        var dlgSize = dlg.getSize();
        dlg.setLocation(
                parentBounds.x + (parentBounds.width - dlgSize.x) / 2,
                parentBounds.y + (parentBounds.height - dlgSize.y) / 2);

        dlg.open();
        org.eclipse.swt.widgets.Display display = dlg.getDisplay();
        while (!dlg.isDisposed()) {
            if (!display.readAndDispatch()) display.sleep();
        }

        if (selectedDir[0] == null) return;
        String dir = selectedDir[0];

        // First confirmation
        int sessionCount = sessionIndex.countSessionsForDirectory(dir);
        org.eclipse.swt.widgets.MessageBox confirm1 = new org.eclipse.swt.widgets.MessageBox(
                app.getShell(), SWT.ICON_WARNING | SWT.YES | SWT.NO);
        confirm1.setText("Confirm Removal");
        confirm1.setMessage("Remove directory '" + dir + "' and " + sessionCount
                + " session" + (sessionCount == 1 ? "" : "s")
                + "?\n\nSession files will be deleted from disk.");
        if (confirm1.open() != SWT.YES) return;

        // Second confirmation
        org.eclipse.swt.widgets.MessageBox confirm2 = new org.eclipse.swt.widgets.MessageBox(
                app.getShell(), SWT.ICON_WARNING | SWT.YES | SWT.NO);
        confirm2.setText("Final Confirmation");
        confirm2.setMessage("This cannot be undone. Are you sure?");
        if (confirm2.open() != SWT.YES) return;

        // Close open frames for this directory
        for (HeadlessRiderFrame frame : new ArrayList<>(openFrames.values())) {
            if (dir.equals(frame.getWorkingDirectory())) {
                app.removeFrame(frame);
                openFrames.remove(frame.getFrameUuid());
            }
        }
        for (ClaudeCodeUiFrame frame : new ArrayList<>(openCcFrames.values())) {
            if (dir.equals(frame.getWorkingDirectory())) {
                app.removeFrame(frame);
                openCcFrames.remove(frame.getFrameUuid());
            }
        }

        // Remove from index, get file names
        java.util.List<String> removedFiles = sessionIndex.removeDirectory(dir);

        // Delete session files from disk
        Path chatsDir = getChatsDir();
        for (String fileName : removedFiles) {
            deleteSessionFiles(chatsDir, fileName);
        }

        sessionListFrame.refresh();
        log.info("Removed directory '{}' with {} sessions", dir, removedFiles.size());
    }

    /**
     * Remove several sessions at once: close any open frame, drop each from the
     * index, and delete its files from disk. Mirrors {@link #removeDirectory}'s
     * cleanup, scoped to individual session ids.
     */
    public void removeSessions(java.util.List<String> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty()) return;

        Path chatsDir = getChatsDir();
        int removed = 0;
        for (String id : sessionIds) {
            // Close an open frame for this session, if any (maps are keyed by uuid == sessionId)
            HeadlessRiderFrame hrFrame = openFrames.get(id);
            if (hrFrame != null) {
                app.removeFrame(hrFrame);
                openFrames.remove(id);
            }
            ClaudeCodeUiFrame ccFrame = openCcFrames.get(id);
            if (ccFrame != null) {
                app.removeFrame(ccFrame);
                openCcFrames.remove(id);
            }

            // De-index (capture file name first) and delete files from disk
            SessionIndex.SessionEntry entry = sessionIndex.findBySessionId(id);
            String fileName = entry != null ? entry.fileName : null;
            sessionIndex.removeSession(id);
            if (fileName != null) {
                deleteSessionFiles(chatsDir, fileName);
            }
            removed++;
        }

        sessionListFrame.refresh();
        log.info("Removed {} session(s)", removed);
    }

    private static String deriveNameFromText(String text, int maxWords) {
        if (text == null || text.isBlank()) return "chat";
        // Strip XML/HTML tags
        String clean = text.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
        String[] words = clean.split(" ");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(words.length, maxWords); i++) {
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(words[i]);
        }
        String name = sb.toString().trim();
        if (name.length() > 60) name = name.substring(0, 60);
        return name.isEmpty() ? "chat" : name;
    }

    private void deleteSessionFiles(Path chatsDir, String baseFileName) {
        // Base: timestamp_uuid.json
        // Related: _mcp.json, _cli_mcp.json, .json_sysprompt.txt
        String baseName = baseFileName.replaceFirst("\\.json$", "");
        String[] suffixes = {".json", "_mcp.json", "_cli_mcp.json", ".json_sysprompt.txt"};
        for (String suffix : suffixes) {
            Path file = chatsDir.resolve(baseName + suffix);
            try {
                java.nio.file.Files.deleteIfExists(file);
            } catch (Exception e) {
                log.warn("Failed to delete session file: {}", file, e);
            }
        }
    }

    public ContentFrame createNew() {
        return createNew(app.getWorkingDirectory());
    }

    public ContentFrame createNew(Path defaultDirectory) {
        String dirKey = defaultDirectory.toString();
        String defaultPromptName = sessionIndex != null
                ? sessionIndex.getDefaultPrompt(dirKey) : null;
        Map<String, String> initialPrompts = sessionIndex != null
                ? sessionIndex.getInitialPrompts(dirKey) : null;
        String defaultInitialPromptName = sessionIndex != null
                ? sessionIndex.getDefaultInitialPromptName(dirKey) : null;
        NewChatDialog dialog = new NewChatDialog(app.getShell(), defaultDirectory,
                promptLibrary.getPrompts(), defaultPromptName, initialPrompts, defaultInitialPromptName);
        if (!dialog.open()) {
            return null;
        }

        String uuid = UUID.randomUUID().toString();
        SessionKind kind = dialog.getSessionKind();
        String wd = dialog.getWorkingDirectory().toString();
        // Persisted per-project session number (addSession() below assigns this same value).
        int displayNum = sessionIndex != null ? sessionIndex.getOrCreateProject(wd).nextSessionNumber : 1;
        List<String> seedDirs = sessionIndex != null ? sessionIndex.getDefaultMcpDirs(wd) : null;

        ContentFrame frame;
        if (kind == SessionKind.CC_UI) {
            ClaudeCodeUiFrame f = new ClaudeCodeUiFrame(this);
            f.setFrameUuid(uuid);
            f.setDisplayNumber(displayNum);
            f.setChatName(dialog.getName());
            f.setWorkingDirectory(wd);
            f.setSystemPrompt(dialog.getSystemPrompt());
            f.setInitialPrompt(dialog.getInitialPrompt());
            f.setModel(dialog.getModel());
            f.setSystemPromptMode(dialog.getSystemPromptMode());
            f.setDebug(dialog.isDebug());
            f.setDefaultMcpDirsToSeed(seedDirs);
            f.setAllowedBuiltinTools(dialog.getAllowedTools());
            f.setChannelEnabled(dialog.getChannelEnabled());
            f.createContent();
            openCcFrames.put(uuid, f);
            frame = f;
        } else {
            HeadlessRiderFrame f = new HeadlessRiderFrame(this);
            f.setFrameUuid(uuid);
            f.setDisplayNumber(displayNum);
            f.setChatName(dialog.getName());
            f.setWorkingDirectory(wd);
            // HR runner has no separate "none" flag: map NONE to an empty prompt
            // (its launch already omits the prompt flags when the text is empty).
            SystemPromptMode hrMode = dialog.getSystemPromptMode();
            f.setSystemPrompt(hrMode == SystemPromptMode.NONE ? null : dialog.getSystemPrompt());
            f.setInitialPrompt(dialog.getInitialPrompt());
            f.setModel(dialog.getModel());
            f.setAppendSystemPrompt(hrMode == SystemPromptMode.APPEND);
            f.setDebug(dialog.isDebug());
            f.setDefaultMcpDirsToSeed(seedDirs);
            f.createContent();
            openFrames.put(uuid, f);
            frame = f;
        }

        app.route(frame, PanelName.CENTER_RIGHT);

        // Register in session index
        if (sessionIndex != null) {
            sessionIndex.addSession(uuid, dialog.getName(), wd,
                    java.time.LocalDateTime.now().format(Globals.TIMESTAMP_FORMAT),
                    getSessionFileName(frame),
                    dialog.getSystemPrompt(),
                    dialog.getInitialPrompt(),
                    dialog.getModel(),
                    kind.key);
            sessionListFrame.refresh();
        }

        log.info("Created '{}' kind={} (uuid={}, wd={})", dialog.getName(), kind, uuid, wd);
        return frame;
    }

    private static String getSessionFileName(ContentFrame frame) {
        if (frame instanceof HeadlessRiderFrame hr) return hr.getSessionFileName();
        if (frame instanceof ClaudeCodeUiFrame cc) return cc.getSessionFileName();
        return null;
    }

    static final Path DEFAULT_CHAT_DIR = Path.of("C:\\Users\\dsodo\\project\\2026\\headless_rider_chats\\hr_default");

    /**
     * Create a new session without dialog, under the given directory,
     * and populate the input area with the given text (without sending).
     */
    public HeadlessRiderFrame createNewWithInput(Path directory, String inputText) {
        return createNewWithInput(directory, inputText, null, false);
    }

    /**
     * Create a new session without dialog.
     * @param directory working directory
     * @param text the text content (selection, or instruction + selection)
     * @param chatNameOverride if non-null, use as chat name instead of deriving from text
     * @param send if true, send immediately; if false, populate input area
     */
    public HeadlessRiderFrame createNewWithInput(Path directory, String text, String chatNameOverride, boolean send) {
        String dirStr = directory.toString();
        String defaultPromptName = sessionIndex != null
                ? sessionIndex.getDefaultPrompt(dirStr) : null;
        String systemPromptText = null;
        if (defaultPromptName != null && promptLibrary != null) {
            systemPromptText = promptLibrary.get(defaultPromptName);
        }

        String chatName = chatNameOverride != null ? chatNameOverride : deriveNameFromText(text, 6);
        String uuid = UUID.randomUUID().toString();
        // Persisted per-project session number (addSession() below assigns this same value).
        int displayNum = sessionIndex != null ? sessionIndex.getOrCreateProject(dirStr).nextSessionNumber : 1;

        HeadlessRiderFrame frame = new HeadlessRiderFrame(this);
        frame.setFrameUuid(uuid);
        frame.setDisplayNumber(displayNum);
        frame.setChatName(chatName);
        frame.setWorkingDirectory(dirStr);
        frame.setSystemPrompt(systemPromptText);
        frame.setModel("default");
        if (sessionIndex != null) {
            frame.setDefaultMcpDirsToSeed(sessionIndex.getDefaultMcpDirs(dirStr));
        }
        frame.createContent();

        openFrames.put(uuid, frame);
        app.route(frame, PanelName.CENTER_RIGHT);

        if (text != null && !text.isEmpty()) {
            if (send) {
                frame.sendExternalMessage(text);
            } else {
                frame.setInputText(text);
            }
        }

        if (sessionIndex != null) {
            sessionIndex.addSession(uuid, chatName, dirStr,
                    java.time.LocalDateTime.now().format(Globals.TIMESTAMP_FORMAT),
                    frame.getSessionFileName(), systemPromptText, null, "opus[1m]");
            sessionListFrame.refresh();
        }

        log.info("Created '{}' (uuid={}, wd={}, send={})", chatName, uuid, directory, send);
        return frame;
    }

    public void renameSession(String sessionId, String newName) {
        if (newName == null || newName.isBlank()) return;

        boolean indexUpdated = sessionIndex != null
                && sessionIndex.renameSession(sessionId, newName);

        SessionIndex.SessionEntry entry = sessionIndex != null
                ? sessionIndex.findBySessionId(sessionId) : null;
        if (entry != null && entry.fileName != null) {
            Path file = getChatsDir().resolve(entry.fileName);
            rewriteSessionHeaderName(file, newName);
        }

        HeadlessRiderFrame open = openFrames.get(sessionId);
        if (open != null) {
            open.setChatName(newName);
        }

        if (indexUpdated && sessionListFrame != null) {
            sessionListFrame.refresh();
        }
    }

    private void rewriteSessionHeaderName(Path file, String newName) {
        try {
            if (!Files.exists(file)) return;
            java.util.List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (lines.isEmpty()) return;
            ObjectNode header = (ObjectNode) MAPPER.readTree(lines.get(0));
            header.put("chatName", newName);
            lines.set(0, header.toString());
            Files.writeString(file, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.error("Failed to rewrite session header: {}", file, e);
        }
    }

    /** Open with the session's stored (created-as) runner — the double-click default. */
    public void openSession(String sessionId) {
        SessionIndex.SessionEntry entry = sessionIndex != null
                ? sessionIndex.findBySessionId(sessionId) : null;
        SessionKind kind = entry != null ? SessionKind.fromKey(entry.kind) : SessionKind.HR;
        openSession(sessionId, kind);
    }

    /** Open with an explicitly chosen runner (the "Open with ..." context-menu items). */
    public void openSession(String sessionId, SessionKind kind) {
        // Already open in either runner — activate. (One Claude session id must not run
        // in two live processes at once, so we never open a second runner for it.)
        HeadlessRiderFrame existingHr = openFrames.get(sessionId);
        if (existingHr != null) {
            app.activate(existingHr);
            return;
        }
        ClaudeCodeUiFrame existingCc = openCcFrames.get(sessionId);
        if (existingCc != null) {
            app.activate(existingCc);
            return;
        }

        SessionIndex.SessionEntry entry = sessionIndex != null
                ? sessionIndex.findBySessionId(sessionId) : null;
        if (entry == null) {
            log.warn("Session not found in index: {}", sessionId);
            return;
        }

        int displayNum = entry.sessionNumber;

        if (kind == SessionKind.CC_UI) {
            ClaudeCodeUiFrame frame = new ClaudeCodeUiFrame(this);
            frame.setFrameUuid(entry.sessionId);
            frame.setDisplayNumber(displayNum);
            frame.setChatName(entry.chatName);
            frame.setWorkingDirectory(entry.workingDirectory);
            frame.createContent();
            openCcFrames.put(entry.sessionId, frame);
            app.route(frame, PanelName.CENTER_RIGHT);
            log.info("Opened CC UI session '{}' (uuid={})", entry.chatName, entry.sessionId);
        } else {
            HeadlessRiderFrame frame = new HeadlessRiderFrame(this);
            frame.setFrameUuid(entry.sessionId);
            frame.setDisplayNumber(displayNum);
            frame.setChatName(entry.chatName);
            frame.setWorkingDirectory(entry.workingDirectory);
            frame.createContent();
            openFrames.put(entry.sessionId, frame);
            app.route(frame, PanelName.CENTER_RIGHT);
            log.info("Opened session '{}' (uuid={})", entry.chatName, entry.sessionId);
        }
    }

    @Override
    public ContentFrame getOrCreateFrame(String frameClassName, ObjectNode suffix) {
        if (frameClassName.equals(ClaudeCodeUiFrame.class.getName())) {
            String uuid = suffix.has("frameUuid") ? suffix.get("frameUuid").asText() : null;
            if (uuid == null) {
                uuid = UUID.randomUUID().toString();
            }

            ClaudeCodeUiFrame existing = openCcFrames.get(uuid);
            if (existing != null) {
                return existing;
            }

            SessionIndex.SessionEntry entry = sessionIndex != null ? sessionIndex.findBySessionId(uuid) : null;
            int displayNum = entry != null ? entry.sessionNumber : 0;

            ClaudeCodeUiFrame frame = new ClaudeCodeUiFrame(this);
            frame.setFrameUuid(uuid);
            frame.setDisplayNumber(displayNum);
            frame.loadFromNode(suffix, null);
            frame.createContent();

            openCcFrames.put(uuid, frame);

            log.info("Restored CC UI #{} (uuid={})", displayNum, uuid);
            return frame;
        }

        if (!frameClassName.equals(HeadlessRiderFrame.class.getName())) {
            return super.getOrCreateFrame(frameClassName, suffix);
        }

        String uuid = suffix.has("frameUuid") ? suffix.get("frameUuid").asText() : null;
        if (uuid == null) {
            uuid = UUID.randomUUID().toString();
        }

        HeadlessRiderFrame existing = openFrames.get(uuid);
        if (existing != null) {
            return existing;
        }

        SessionIndex.SessionEntry entry = sessionIndex != null ? sessionIndex.findBySessionId(uuid) : null;
        int displayNum = entry != null ? entry.sessionNumber : 0;

        HeadlessRiderFrame frame = new HeadlessRiderFrame(this);
        frame.setFrameUuid(uuid);
        frame.setDisplayNumber(displayNum);
        frame.loadFromNode(suffix, null);
        frame.createContent();

        openFrames.put(uuid, frame);

        log.info("Restored Chat #{} (uuid={})", displayNum, uuid);
        return frame;
    }

    @Override
    public void onFrameClosed(ContentFrame frame) {
        if (frame instanceof HeadlessRiderFrame hrf) {
            openFrames.remove(hrf.getFrameUuid());
            log.debug("Closed Chat #{} (uuid={})", hrf.getDisplayNumber(), hrf.getFrameUuid());
        } else if (frame instanceof ClaudeCodeUiFrame ccf) {
            openCcFrames.remove(ccf.getFrameUuid());
            log.debug("Closed CC UI #{} (uuid={})", ccf.getDisplayNumber(), ccf.getFrameUuid());
        }
    }

    public App getApp() {
        return app;
    }

    public Map<String, HeadlessRiderFrame> getOpenFrames() {
        return openFrames;
    }

    /** Push a message into a session's channel (app -> Claude Code). Safe from any thread. */
    public void pushChannelMessage(String sessionId, String content, Map<String, String> meta) {
        channelHub.push(sessionId, content, meta);
    }

    @Override
    public List<McpSessionProvider.Session> listMcpSessions() {
        List<McpSessionProvider.Session> sessions = new ArrayList<>();
        for (var entry : openFrames.entrySet()) {
            if (!entry.getValue().isDisposed()) sessions.add(new McpSessionProvider.Session(
                    "headless_rider:" + entry.getKey(), "HR: " + entry.getValue().getTitle(), entry.getValue()));
        }
        for (var entry : openCcFrames.entrySet()) {
            if (!entry.getValue().isDisposed()) sessions.add(new McpSessionProvider.Session(
                    "headless_rider:" + entry.getKey(), "Claude Code: " + entry.getValue().getTitle(), entry.getValue()));
        }
        return sessions;
    }

    // ---- SessionNotifier: let other subapps (e.g. the TinyMCE editor) notify a CC session ----

    @Override
    public List<SessionNotifier.Target> listTargets() {
        List<SessionNotifier.Target> targets = new ArrayList<>();
        for (Map.Entry<String, ClaudeCodeUiFrame> e : openCcFrames.entrySet()) {
            ClaudeCodeUiFrame frame = e.getValue();
            if (frame.isChannelEnabled()) {
                targets.add(new SessionNotifier.Target(e.getKey(), frame.getTitle()));
            }
        }
        return targets;
    }

    @Override
    public void notifyTarget(String targetId, String message) {
        pushChannelMessage(targetId, message, Map.of());
    }

    /**
     * Send a message to an existing session by its UUID.
     * Must be called on the SWT thread.
     */
    public void sendToSession(String sessionId, String message) {
        HeadlessRiderFrame frame = openFrames.get(sessionId);
        if (frame == null) {
            log.warn("Session not found: {}", sessionId);
            return;
        }
        app.activate(frame);
        frame.sendExternalMessage(message);
    }

    /**
     * Create a new session and immediately send a message.
     * Must be called on the SWT thread.
     */
    public void createNewAndSend(String message) {
        ContentFrame frame = createNew();
        if (frame instanceof HeadlessRiderFrame hr) {
            hr.sendExternalMessage(message);
        }
    }

    @Override
    public boolean canCreateNew() {
        return true;
    }

    @Override
    public String getMenuLabel() {
        return "Chat";
    }

    @Override
    public void stopSubapp() {
        log.debug("Stopping HeadlessRiderSubapp");

        for (HeadlessRiderFrame frame : new ArrayList<>(openFrames.values())) {
            app.removeFrame(frame);
        }
        openFrames.clear();

        for (ClaudeCodeUiFrame frame : new ArrayList<>(openCcFrames.values())) {
            app.removeFrame(frame);
        }
        openCcFrames.clear();

        if (addinServer != null) {
            addinServer.stop();
            addinServer = null;
        }

        if (mcpServer != null) {
            mcpServer.stop();
            mcpServer = null;
            log.info("MCP server stopped");
        }

        if (toolbarButton != null && !toolbarButton.isDisposed()) {
            toolbarButton.dispose();
            toolbarButton = null;
            app.getToolbar().layout(true);
        }

        if (menuItem != null && !menuItem.isDisposed()) {
            menuItem.dispose();
            menuItem = null;
        }

        if (removeDirMenuItem != null && !removeDirMenuItem.isDisposed()) {
            removeDirMenuItem.dispose();
            removeDirMenuItem = null;
        }

        saveCfg();
        log.info("HeadlessRiderSubapp stopped");
    }
}
