package com.sodol.japp.subapps.codex_ui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.dscw.mcp.generic.McpBackendSettingsCfg;
import com.sodol.dscw.mcp.generic.McpContext;
import com.sodol.dscw.mcp.generic.McpServerBackend;
import com.sodol.infra.SandboxRegistryRealPaths;
import com.sodol.japp.core.App;
import com.sodol.japp.core.ContentFrame;
import com.sodol.japp.core.Globals;
import com.sodol.japp.core.McpSessionProvider;
import com.sodol.japp.core.McpToolContributor;
import com.sodol.japp.core.PanelName;
import com.sodol.japp.core.Subapp;
import com.sodol.japp.core.cfg.DS_Label;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.japp.subapps.headless_rider.HeadlessRiderTools;
import com.sodol.japp.subapps.headless_rider.SessionIndex;
import com.sodol.japp.ui.ToolbarButton;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.MenuItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Codex UI: interactive OpenAI Codex CLI sessions in the shell, with their own chat DB
 * (session files + index.json), a Sessions list, per-project defaults, and a per-session
 * hr-mcp tool server. Sibling of HeadlessRiderSubapp; reuses its chat-DB classes
 * ({@link SessionIndex}, per-session MCP config, prompt dialogs) and the tool registry.
 *
 * <p>Runs on its own MCP port so both subapps can be enabled in one app without a clash.</p>
 */
public class CodexUiSubapp extends Subapp implements DS_SingleRowCfg, McpSessionProvider {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Persisted in index.json and the session header as the session's kind. */
    static final String SESSION_KIND = "codex_ui";

    private static final String CHATS_DIR = "data_runtime/codex_ui_chats";
    // Scan cache for Codex's own sessions folder; lives beside the chat DB it is listed with.
    private static final String ROLLOUT_CACHE_FILE = "codex_rollout_cache.json";

    private final Map<String, CodexUiFrame> openFrames = new HashMap<>();
    // Codex session ids claimed by live frames this run (arbitrates rollout discovery).
    private final Set<String> claimedCodexSessions = new HashSet<>();

    @DS_ORM protected int mcpPort = 8300;

    // When enabled, spawned `codex` processes get CODEX_HOME pointed at codexHome
    // (isolates this app's Codex state — config, auth, sessions — from the user's ~/.codex).
    @DS_ORM @DS_Label("Use custom Codex home dir") protected boolean useCodexHome = false;
    @DS_ORM @DS_Label("Codex home dir (CODEX_HOME)") protected Path codexHome;

    // Where this subapp keeps its chat database. Blank = the default CHATS_DIR (relative to
    // the working dir). Snapshotted at startup, so a change takes effect only on restart.
    @DS_ORM @DS_Label("Codex UI data/storage dir (blank = default; restart to apply)") protected Path dataDir;

    private ToolbarButton toolbarButton;
    private MenuItem menuItem;
    private MenuItem removeDirMenuItem;
    private SessionIndex sessionIndex;
    private CodexRolloutIndex rolloutIndex;
    private Path chatsDirResolved;
    private final CodexSessionListFrame sessionListFrame;
    private McpServerBackend mcpServer;

    public CodexUiSubapp(App app) {
        super(app);
        sessionListFrame = new CodexSessionListFrame(this);
    }

    // =========================================================================
    // Codex home / storage dir
    // =========================================================================

    /** Extra env for spawned {@code codex} processes (CODEX_HOME), or null to inherit. */
    public Map<String, String> codexEnvOverride() {
        Path dir = resolvedCodexHome();
        if (dir == null) {
            return null;
        }
        try {
            Files.createDirectories(dir);
        } catch (Exception e) {
            log.warn("Could not create Codex home dir {}: {}", dir, e.toString());
        }
        return Map.of("CODEX_HOME", dir.toString());
    }

    /** The configured Codex home when the feature is on, else null (= default ~/.codex). */
    public Path resolvedCodexHome() {
        if (useCodexHome && codexHome != null && !codexHome.toString().isBlank()) {
            return codexHome;
        }
        return null;
    }

    /** Human-readable Codex home for the session Properties tab. */
    public String codexHomeLabel() {
        Path dir = resolvedCodexHome();
        return dir != null ? dir.toString() : "(default - Codex's ~/.codex)";
    }

    /** Where this subapp keeps its chat database; snapshotted at startup. */
    public Path getChatsDir() {
        return chatsDirResolved != null ? chatsDirResolved : resolveChatsDir();
    }

    private Path resolveChatsDir() {
        if (dataDir != null && !dataDir.toString().isBlank()) {
            return dataDir.isAbsolute()
                    ? dataDir
                    : app.getWorkingDirectory().resolve(dataDir);
        }
        return app.getWorkingDirectory().resolve(CHATS_DIR);
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    @Override
    public void initSubapp() {
        loadCfg();

        chatsDirResolved = resolveChatsDir();

        sessionIndex = new SessionIndex(getChatsDir());
        sessionIndex.load();
        rolloutIndex = new CodexRolloutIndex(getChatsDir().resolve(ROLLOUT_CACHE_FILE));
        sessionListFrame.refresh();
        sessionListFrame.rescanExternal();

        startMcpServer();

        createToolbarButton();
        createMenuItems();
        log.debug("CodexUiSubapp initialized");
    }

    private void startMcpServer() {
        McpBackendSettingsCfg settings = new McpBackendSettingsCfg() {
            @Override
            public int getMcpPort() { return CodexUiSubapp.this.mcpPort; }
            @Override
            public boolean isStandaloneMode() { return true; }
            @Override
            public boolean isAuthEnabled() { return false; }
        };

        mcpServer = new McpServerBackend(settings, "CodexUiMcp", "1.0.0",
                "MCP server for Codex UI chat sessions");
        try {
            mcpServer.start();
            log.info("MCP server started on port {}", mcpPort);
        } catch (Exception e) {
            log.error("Failed to start MCP server on port {}", mcpPort, e);
        }
    }

    /** Create (or refresh) the MCP context for a session with its own sandbox roots. */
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
        // No Display: Codex has no permission-prompt tool; approvals happen in its TUI.
        HeadlessRiderTools.registerTools(ctx, registry, null);
        for (McpToolContributor contributor : app.findSubapps(McpToolContributor.class)) {
            contributor.registerMcpTools(ctx, registry, "codex_ui:" + sessionId);
        }

        log.info("Created MCP context for session {} with {} roots", sessionId, allRoots.size());
    }

    @Override
    public List<McpSessionProvider.Session> listMcpSessions() {
        List<McpSessionProvider.Session> sessions = new ArrayList<>();
        for (var entry : openFrames.entrySet()) {
            if (!entry.getValue().isDisposed()) sessions.add(new McpSessionProvider.Session(
                    "codex_ui:" + entry.getKey(), "Codex: " + entry.getValue().getTitle(), entry.getValue()));
        }
        return sessions;
    }

    public int getMcpPort() {
        return mcpPort;
    }

    public SessionIndex getSessionIndex() {
        return sessionIndex;
    }

    public App getApp() {
        return app;
    }

    /**
     * Claim a Codex session id for a frame. Returns false if another live frame already
     * holds it, so a rollout-discovery race never assigns one Codex thread to two frames.
     */
    public synchronized boolean claimCodexSession(String codexSessionId) {
        return claimedCodexSessions.add(codexSessionId);
    }

    synchronized void releaseCodexSession(String codexSessionId) {
        if (codexSessionId != null) claimedCodexSessions.remove(codexSessionId);
    }

    /** The Codex session id recorded in a session's header, or null (e.g. never discovered). */
    public String readCodexSessionId(SessionIndex.SessionEntry entry) {
        if (entry == null || entry.fileName == null || entry.fileName.isBlank()) return null;
        Path file = getChatsDir().resolve(entry.fileName);
        try {
            // A blank or odd file name resolves to the chats directory itself; reading that was a warning per entry at every start.
            if (!Files.isRegularFile(file)) return null;
            try (var r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line = r.readLine();
                if (line == null || line.isBlank()) return null;
                String id = MAPPER.readTree(line).path("codexSessionId").asText(null);
                return id == null || id.isEmpty() ? null : id;
            }
        } catch (Exception e) {
            log.warn("Failed to read session header: {}", file, e);
            return null;
        }
    }

    private void createToolbarButton() {
        toolbarButton = app.getToolbar().getSubappsSection().addButton(
                "CX",
                "New Codex Chat",
                this::createNew
        );
    }

    private void createMenuItems() {
        Menu newMenu = app.getMenu().getNewMenu();
        menuItem = new MenuItem(newMenu, SWT.PUSH);
        menuItem.setText("Codex C&hat");
        menuItem.addListener(SWT.Selection, e -> createNew());

        Menu fileMenu = app.getMenu().getFileMenu();
        removeDirMenuItem = new MenuItem(fileMenu, SWT.PUSH);
        removeDirMenuItem.setText("Remove Directory from Codex Chat DB...");
        removeDirMenuItem.addListener(SWT.Selection, e -> showRemoveDirectoryDialog());
    }

    // =========================================================================
    // Remove directory / sessions
    // =========================================================================

    private void showRemoveDirectoryDialog() {
        if (sessionIndex == null) return;

        Set<String> dirs = sessionIndex.getKnownDirectories();
        if (dirs.isEmpty()) {
            org.eclipse.swt.widgets.MessageBox empty = new org.eclipse.swt.widgets.MessageBox(
                    app.getShell(), SWT.ICON_INFORMATION | SWT.OK);
            empty.setText("Remove Directory");
            empty.setMessage("No directories in Codex chat database.");
            empty.open();
            return;
        }

        org.eclipse.swt.widgets.Shell dlg = new org.eclipse.swt.widgets.Shell(
                app.getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        dlg.setText("Remove Directory from Codex Chat DB");
        dlg.setLayout(new org.eclipse.swt.layout.GridLayout(1, false));

        org.eclipse.swt.widgets.Label label = new org.eclipse.swt.widgets.Label(dlg, SWT.NONE);
        label.setText("Select directory to remove:");

        org.eclipse.swt.widgets.List listWidget = new org.eclipse.swt.widgets.List(
                dlg, SWT.BORDER | SWT.SINGLE | SWT.V_SCROLL);
        listWidget.setLayoutData(new org.eclipse.swt.layout.GridData(
                SWT.FILL, SWT.FILL, true, true));

        List<String> dirList = new ArrayList<>(dirs);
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

        int sessionCount = sessionIndex.countSessionsForDirectory(dir);
        org.eclipse.swt.widgets.MessageBox confirm1 = new org.eclipse.swt.widgets.MessageBox(
                app.getShell(), SWT.ICON_WARNING | SWT.YES | SWT.NO);
        confirm1.setText("Confirm Removal");
        confirm1.setMessage("Remove directory '" + dir + "' and " + sessionCount
                + " session" + (sessionCount == 1 ? "" : "s")
                + "?\n\nSession files will be deleted from disk.");
        if (confirm1.open() != SWT.YES) return;

        org.eclipse.swt.widgets.MessageBox confirm2 = new org.eclipse.swt.widgets.MessageBox(
                app.getShell(), SWT.ICON_WARNING | SWT.YES | SWT.NO);
        confirm2.setText("Final Confirmation");
        confirm2.setMessage("This cannot be undone. Are you sure?");
        if (confirm2.open() != SWT.YES) return;

        for (CodexUiFrame frame : new ArrayList<>(openFrames.values())) {
            if (dir.equals(frame.getWorkingDirectory())) {
                app.removeFrame(frame);
                openFrames.remove(frame.getFrameUuid());
            }
        }

        List<String> removedFiles = sessionIndex.removeDirectory(dir);

        Path chatsDir = getChatsDir();
        for (String fileName : removedFiles) {
            deleteSessionFiles(chatsDir, fileName);
        }

        sessionListFrame.refresh();
        log.info("Removed directory '{}' with {} sessions", dir, removedFiles.size());
    }

    /** Remove several sessions: close open frames, de-index, delete files from disk. */
    public void removeSessions(List<String> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty()) return;

        Path chatsDir = getChatsDir();
        int removed = 0;
        for (String id : sessionIds) {
            CodexUiFrame frame = openFrames.get(id);
            if (frame != null) {
                app.removeFrame(frame);
                openFrames.remove(id);
            }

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

    private void deleteSessionFiles(Path chatsDir, String baseFileName) {
        // Base: timestamp_uuid.json; related: _mcp.json
        String baseName = baseFileName.replaceFirst("\\.json$", "");
        String[] suffixes = {".json", "_mcp.json"};
        for (String suffix : suffixes) {
            Path file = chatsDir.resolve(baseName + suffix);
            try {
                Files.deleteIfExists(file);
            } catch (Exception e) {
                log.warn("Failed to delete session file: {}", file, e);
            }
        }
    }

    // =========================================================================
    // External Codex sessions (rollouts this app did not create)
    // =========================================================================

    /**
     * The Codex session ids already adopted into the chat DB. Costs one small header read per
     * indexed session: our own session files are a header plus a marker line, unlike Codex's
     * rollouts.
     */
    public Set<String> adoptedCodexIds() {
        Set<String> ids = new HashSet<>();
        if (sessionIndex == null) return ids;
        // Copied because this runs on the scan worker while the UI may be adding sessions.
        for (SessionIndex.SessionEntry entry : new ArrayList<>(sessionIndex.getSessions())) {
            String id = readCodexSessionId(entry);
            if (id != null) ids.add(id);
        }
        return ids;
    }

    /**
     * Codex's own sessions that are not in our chat DB, newest first. Walks and parses the
     * rollout tree (cached after the first pass), so callers must run it off the UI thread.
     */
    public List<CodexTranscriptReader.RolloutInfo> listExternalRollouts() {
        if (rolloutIndex == null) return List.of();
        Set<String> adopted = adoptedCodexIds();
        List<CodexTranscriptReader.RolloutInfo> out = new ArrayList<>();
        for (CodexTranscriptReader.RolloutInfo info : rolloutIndex.list(resolvedCodexHome())) {
            if (!adopted.contains(info.sessionId())) out.add(info);
        }
        return out;
    }

    /** Drop the rollout scan cache so the next listing re-reads every session file. */
    public void invalidateRolloutCache() {
        if (rolloutIndex != null) rolloutIndex.invalidate();
    }

    /**
     * Adopt an external rollout into the chat DB and open it as a live session.
     *
     * <p>Adoption writes a session file carrying the rollout's id as {@code codexSessionId},
     * which is the single thing {@link CodexUiFrame} needs to launch {@code codex resume <id>}
     * rather than a fresh thread. Everything downstream — transcript, export, rename, removal —
     * then works unchanged, because it all reads that same header field.</p>
     *
     * @return the new chat-DB session id, or null when adoption failed
     */
    public String adoptAndOpen(CodexTranscriptReader.RolloutInfo info) {
        String sessionId = adopt(info);
        if (sessionId == null) return null;
        sessionListFrame.refresh();
        openSession(sessionId);
        return sessionId;
    }

    private String adopt(CodexTranscriptReader.RolloutInfo info) {
        if (sessionIndex == null || info == null) return null;

        String uuid = UUID.randomUUID().toString();
        String wd = info.cwd();
        String chatName = adoptedChatName(info);
        String createdAt = info.startedAt() != null && !info.startedAt().isEmpty()
                ? info.startedAt()
                : java.time.LocalDateTime.now().format(Globals.TIMESTAMP_FORMAT);

        Path file;
        try {
            Path chatsDir = getChatsDir();
            Files.createDirectories(chatsDir);
            String stamp = java.time.LocalDateTime.now().format(Globals.FILENAME_TIMESTAMP_FORMAT);
            file = chatsDir.resolve(stamp + "_" + uuid.replace('-', '_') + ".json");
            ObjectNode header = MAPPER.createObjectNode()
                    .put("sessionId", uuid)
                    .put("chatName", chatName)
                    .put("workingDirectory", wd)
                    .put("createdAt", createdAt)
                    .put("kind", SESSION_KIND)
                    .put("codexSessionId", info.sessionId());
            // The thread already has whatever tools it was started with; taking Codex's own
            // shell away mid-conversation would be a surprise, so adopted sessions keep it.
            header.put("disableShellTools", false);
            Files.writeString(file, MAPPER.writeValueAsString(header) + "\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.error("Failed to write session file adopting Codex session {}", info.sessionId(), e);
            return null;
        }

        sessionIndex.addSession(uuid, chatName, wd, createdAt, file.getFileName().toString(),
                null, null, null, SESSION_KIND);
        log.info("Adopted Codex session {} ({}) as '{}' (uuid={})",
                info.sessionId(), info.file(), chatName, uuid);
        return uuid;
    }

    /** Name an adopted session after its first user message, falling back to its start time. */
    private static String adoptedChatName(CodexTranscriptReader.RolloutInfo info) {
        String title = info.title();
        if (title != null && !title.isBlank()) return title;
        String started = info.startedAt();
        return (started == null || started.isEmpty()) ? "Codex session" : "Codex " + started;
    }

    // =========================================================================
    // Create / open / rename
    // =========================================================================

    public ContentFrame createNew() {
        return createNew(app.getWorkingDirectory());
    }

    public ContentFrame createNew(Path defaultDirectory) {
        String dirKey = defaultDirectory.toString();
        Map<String, String> initialPrompts = sessionIndex != null
                ? sessionIndex.getInitialPrompts(dirKey) : null;
        String defaultInitialPromptName = sessionIndex != null
                ? sessionIndex.getDefaultInitialPromptName(dirKey) : null;
        NewCodexChatDialog dialog = new NewCodexChatDialog(app.getShell(), defaultDirectory,
                initialPrompts, defaultInitialPromptName);
        if (!dialog.open()) {
            return null;
        }

        String uuid = UUID.randomUUID().toString();
        String wd = dialog.getWorkingDirectory().toString();
        int displayNum = sessionIndex != null ? sessionIndex.getOrCreateProject(wd).nextSessionNumber : 1;
        List<String> seedDirs = sessionIndex != null ? sessionIndex.getDefaultMcpDirs(wd) : null;

        CodexUiFrame f = new CodexUiFrame(this);
        f.setFrameUuid(uuid);
        f.setDisplayNumber(displayNum);
        f.setChatName(dialog.getName());
        f.setWorkingDirectory(wd);
        f.setInitialPrompt(dialog.getInitialPrompt());
        f.setModel(dialog.getModel());
        f.setReasoningEffort(dialog.getReasoningEffort());
        f.setSandbox(dialog.getSandbox());
        f.setApproval(dialog.getApproval());
        f.setDisableShellTools(dialog.isDisableShellTools());
        f.setDefaultMcpDirsToSeed(seedDirs);
        f.createContent();
        openFrames.put(uuid, f);

        app.route(f, PanelName.CENTER_RIGHT);

        if (sessionIndex != null) {
            sessionIndex.addSession(uuid, dialog.getName(), wd,
                    java.time.LocalDateTime.now().format(Globals.TIMESTAMP_FORMAT),
                    f.getSessionFileName(),
                    null,
                    dialog.getInitialPrompt(),
                    dialog.getModel(),
                    SESSION_KIND);
            sessionListFrame.refresh();
        }

        log.info("Created Codex chat '{}' (uuid={}, wd={})", dialog.getName(), uuid, wd);
        return f;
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

        CodexUiFrame open = openFrames.get(sessionId);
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
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (lines.isEmpty()) return;
            ObjectNode header = (ObjectNode) MAPPER.readTree(lines.get(0));
            header.put("chatName", newName);
            lines.set(0, header.toString());
            Files.writeString(file, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.error("Failed to rewrite session header: {}", file, e);
        }
    }

    public void openSession(String sessionId) {
        CodexUiFrame existing = openFrames.get(sessionId);
        if (existing != null) {
            app.activate(existing);
            return;
        }

        SessionIndex.SessionEntry entry = sessionIndex != null
                ? sessionIndex.findBySessionId(sessionId) : null;
        if (entry == null) {
            log.warn("Session not found in index: {}", sessionId);
            return;
        }

        CodexUiFrame frame = new CodexUiFrame(this);
        frame.setFrameUuid(entry.sessionId);
        frame.setDisplayNumber(entry.sessionNumber);
        frame.setChatName(entry.chatName);
        frame.setWorkingDirectory(entry.workingDirectory);
        frame.createContent();
        openFrames.put(entry.sessionId, frame);
        app.route(frame, PanelName.CENTER_RIGHT);
        log.info("Opened Codex UI session '{}' (uuid={})", entry.chatName, entry.sessionId);
    }

    @Override
    public ContentFrame getOrCreateFrame(String frameClassName, ObjectNode suffix) {
        if (!frameClassName.equals(CodexUiFrame.class.getName())) {
            return super.getOrCreateFrame(frameClassName, suffix);
        }

        String uuid = suffix.has("frameUuid") ? suffix.get("frameUuid").asText() : null;
        if (uuid == null) {
            uuid = UUID.randomUUID().toString();
        }

        CodexUiFrame existing = openFrames.get(uuid);
        if (existing != null) {
            return existing;
        }

        SessionIndex.SessionEntry entry = sessionIndex != null ? sessionIndex.findBySessionId(uuid) : null;
        int displayNum = entry != null ? entry.sessionNumber : 0;

        CodexUiFrame frame = new CodexUiFrame(this);
        frame.setFrameUuid(uuid);
        frame.setDisplayNumber(displayNum);
        frame.loadFromNode(suffix, null);
        frame.createContent();

        openFrames.put(uuid, frame);

        log.info("Restored Codex UI #{} (uuid={})", displayNum, uuid);
        return frame;
    }

    @Override
    public void onFrameClosed(ContentFrame frame) {
        if (frame instanceof CodexUiFrame f) {
            openFrames.remove(f.getFrameUuid());
            releaseCodexSession(f.getCodexSessionId());
            log.debug("Closed Codex UI #{} (uuid={})", f.getDisplayNumber(), f.getFrameUuid());
        }
    }

    @Override
    public boolean canCreateNew() {
        return true;
    }

    @Override
    public String getMenuLabel() {
        return "Codex Chat";
    }

    @Override
    public void stopSubapp() {
        log.debug("Stopping CodexUiSubapp");

        for (CodexUiFrame frame : new ArrayList<>(openFrames.values())) {
            app.removeFrame(frame);
        }
        openFrames.clear();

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
        log.info("CodexUiSubapp stopped");
    }
}
