package com.sodol.japp.subapps.codex_ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.core.FontDataCfg;
import com.sodol.japp.core.Global_UI_Utils;
import com.sodol.japp.core.Globals;
import com.sodol.japp.core.PanelName;
import com.sodol.japp.core.SingletonFrame;
import com.sodol.japp.subapps.headless_rider.CcTranscriptMarkdown;
import com.sodol.japp.subapps.headless_rider.CcTranscriptReader;
import com.sodol.japp.subapps.headless_rider.PromptLibraryDialog;
import com.sodol.japp.subapps.headless_rider.SessionIndex;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.DirectoryDialog;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Sessions list for the Codex UI subapp: the chat DB grouped by project directory. Copy of
 * the HeadlessRider SessionListFrame with the Claude-only items removed ("Open with" runner
 * choice, system-prompt default) and export wired to the Codex rollout reader.
 */
public class CodexSessionListFrame extends SingletonFrame {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private static final ObjectMapper mapper = new ObjectMapper();

    private final CodexUiSubapp subapp;
    private Tree tree;
    private Font treeFont;
    private Font boldFont;

    // UI state preserved across rebuilds and persisted when pinned: the user's *collapsed*
    // nodes (deviation from the default-expanded state), so new nodes stay expanded.
    private final Set<String> collapsedKeys = new HashSet<>();
    private String savedTopKey;
    private boolean initialBuildDone;

    // Codex's own sessions that are not in our chat DB, shown alongside ours so the frame lists
    // what actually exists on disk. Refilled off-thread by rescanExternal(); read on the UI
    // thread by buildTree().
    private List<CodexTranscriptReader.RolloutInfo> externalRollouts = new ArrayList<>();
    private boolean showExternal = true;
    private volatile boolean scanning;

    // A rollout touched this recently is probably open in another Codex process. Resuming it
    // would put two writers on one append-only file, so we ask first.
    private static final long ACTIVE_ROLLOUT_WINDOW_MS = 60_000;

    public CodexSessionListFrame(CodexUiSubapp subapp) {
        super(subapp);
        this.subapp = subapp;
        createContent();
    }

    @Override
    public String getTitle() {
        return "Codex Sessions";
    }

    @Override
    public PanelName getDefaultPanel() {
        return PanelName.LEFT_UPPER;
    }

    @Override
    public void createContent() {
        setLayout(new FillLayout());

        tree = new Tree(this, SWT.BORDER | SWT.SINGLE);

        updateFonts();

        tree.addListener(SWT.Collapse, e -> {
            String key = nodeKey(e.item instanceof TreeItem ti ? ti : null);
            if (key != null) collapsedKeys.add(key);
        });
        tree.addListener(SWT.Expand, e -> {
            String key = nodeKey(e.item instanceof TreeItem ti ? ti : null);
            if (key != null) collapsedKeys.remove(key);
        });

        // Tooltip showing full path for directory items
        tree.addListener(SWT.MouseHover, e -> {
            TreeItem item = tree.getItem(new org.eclipse.swt.graphics.Point(e.x, e.y));
            if (item != null && item.getData("dir") != null) {
                tree.setToolTipText((String) item.getData("dir"));
            } else {
                tree.setToolTipText(null);
            }
        });

        // Double-click opens session
        tree.addListener(SWT.MouseDoubleClick, e -> {
            TreeItem[] selection = tree.getSelection();
            if (selection.length == 0) return;

            TreeItem item = selection[0];
            if (item.getData("rollout") instanceof CodexTranscriptReader.RolloutInfo info) {
                openExternalRollout(info);
                return;
            }
            String sessionId = (String) item.getData("sessionId");
            if (sessionId == null) return;

            subapp.openSession(sessionId);
        });

        Menu menu = new Menu(tree);
        tree.setMenu(menu);

        menu.addListener(SWT.Show, e -> {
            for (MenuItem mi : menu.getItems()) {
                mi.dispose();
            }

            TreeItem[] selection = tree.getSelection();
            TreeItem item = selection.length > 0 ? selection[0] : null;

            String sessionId = item != null ? (String) item.getData("sessionId") : null;
            String dir = item != null ? (String) item.getData("dir") : null;
            CodexTranscriptReader.RolloutInfo rollout =
                    item != null && item.getData("rollout") instanceof CodexTranscriptReader.RolloutInfo r
                            ? r : null;

            // "Open as Live Session" — external rollouts; adopts into the chat DB, then resumes.
            if (rollout != null) {
                MenuItem adoptItem = new MenuItem(menu, SWT.PUSH);
                adoptItem.setText("Open as Live Session");
                adoptItem.addListener(SWT.Selection, ev -> openExternalRollout(rollout));

                MenuItem idItem = new MenuItem(menu, SWT.PUSH);
                idItem.setText("Codex id: " + rollout.sessionId());
                idItem.setEnabled(false);

                new MenuItem(menu, SWT.SEPARATOR);
            }

            // "Open" — session items
            if (sessionId != null) {
                String capturedOpenId = sessionId;
                MenuItem openItem = new MenuItem(menu, SWT.PUSH);
                openItem.setText("Open");
                openItem.addListener(SWT.Selection, ev -> subapp.openSession(capturedOpenId));
            }

            // "Rename..." — session items
            if (sessionId != null) {
                MenuItem renameItem = new MenuItem(menu, SWT.PUSH);
                renameItem.setText("Rename...");
                String currentName = item.getData("chatName") != null
                        ? (String) item.getData("chatName") : "";
                String capturedSessionId = sessionId;
                renameItem.addListener(SWT.Selection, ev -> openRenameDialog(capturedSessionId, currentName));
            }

            // "Remove" — session items
            if (sessionId != null) {
                MenuItem removeItem = new MenuItem(menu, SWT.PUSH);
                removeItem.setText("Remove");
                removeItem.addListener(SWT.Selection, ev -> {
                    SessionIndex index = subapp.getSessionIndex();
                    if (index != null) {
                        index.removeSession(sessionId);
                        refresh();
                    }
                });
            }

            // "Export as Markdown..." — session items; sourced from the Codex rollout.
            if (sessionId != null) {
                SessionIndex idx = subapp.getSessionIndex();
                SessionIndex.SessionEntry entry = idx != null ? idx.findBySessionId(sessionId) : null;
                if (entry != null) {
                    MenuItem exportItem = new MenuItem(menu, SWT.PUSH);
                    exportItem.setText("Export as Markdown...");
                    exportItem.addListener(SWT.Selection, ev -> exportSessionAsMarkdown(entry));
                }
            }

            // "Set Default Initial Prompt..." — directory nodes
            if (dir != null) {
                MenuItem initialItem = new MenuItem(menu, SWT.PUSH);
                SessionIndex idx2 = subapp.getSessionIndex();
                String currentInitialName = idx2 != null ? idx2.getDefaultInitialPromptName(dir) : null;
                initialItem.setText("Set Default Initial Prompt..."
                        + (currentInitialName != null ? " [" + currentInitialName + "]" : ""));
                String capturedDir2 = dir;
                initialItem.addListener(SWT.Selection,
                        ev -> openDefaultInitialPromptPicker(capturedDir2));
            }

            // "Edit Initial Prompts..." — directory nodes
            if (dir != null) {
                MenuItem editInitialItem = new MenuItem(menu, SWT.PUSH);
                editInitialItem.setText("Edit Initial Prompts...");
                String capturedDir2b = dir;
                editInitialItem.addListener(SWT.Selection,
                        ev -> openEditInitialPromptsDialog(capturedDir2b));
            }

            // "Set Default MCP Dirs..." — directory nodes
            if (dir != null) {
                MenuItem mcpItem = new MenuItem(menu, SWT.PUSH);
                SessionIndex idx3 = subapp.getSessionIndex();
                List<String> currentMcpDirs = idx3 != null ? idx3.getDefaultMcpDirs(dir) : null;
                int n = currentMcpDirs != null ? currentMcpDirs.size() : 0;
                mcpItem.setText("Set Default MCP Dirs..." + (n > 0 ? " [" + n + " dir" + (n == 1 ? "" : "s") + "]" : ""));
                String capturedDir3 = dir;
                List<String> capturedDirs = currentMcpDirs != null ? new ArrayList<>(currentMcpDirs) : new ArrayList<>();
                mcpItem.addListener(SWT.Selection,
                        ev -> openDefaultMcpDirsDialog(capturedDir3, capturedDirs));
            }

            // "New Session"
            MenuItem newItem = new MenuItem(menu, SWT.PUSH);
            newItem.setText("New Session");

            Path defaultDir = null;
            if (dir != null) {
                defaultDir = Path.of(dir);
            } else if ((sessionId != null || rollout != null) && item.getParentItem() != null) {
                String parentDir = (String) item.getParentItem().getData("dir");
                if (parentDir != null) {
                    defaultDir = Path.of(parentDir);
                }
            }

            Path finalDir = defaultDir;
            newItem.addListener(SWT.Selection, ev -> {
                if (finalDir != null) {
                    subapp.createNew(finalDir);
                } else {
                    subapp.createNew();
                }
            });

            // "Add Directory..."
            MenuItem addDirItem = new MenuItem(menu, SWT.PUSH);
            addDirItem.setText("Add Directory...");
            addDirItem.addListener(SWT.Selection, ev -> {
                DirectoryDialog dd = new DirectoryDialog(tree.getShell());
                dd.setMessage("Select directory to add");
                String selected = dd.open();
                if (selected != null && Files.isDirectory(Path.of(selected))) {
                    SessionIndex idx = subapp.getSessionIndex();
                    if (idx != null) {
                        idx.addDirectory(selected);
                        refresh();
                    }
                }
            });

            // "Remove Multiple Sessions..." — scoped to the clicked project's directory
            if (finalDir != null) {
                new MenuItem(menu, SWT.SEPARATOR);
                String removalDir = finalDir.toString();
                MenuItem removeMultiItem = new MenuItem(menu, SWT.PUSH);
                removeMultiItem.setText("Remove Multiple Sessions...");
                removeMultiItem.addListener(SWT.Selection, ev -> openRemoveMultipleDialog(removalDir));
            }

            // Codex's own sessions folder — listing controls, always available.
            new MenuItem(menu, SWT.SEPARATOR);

            MenuItem showExternalItem = new MenuItem(menu, SWT.CHECK);
            showExternalItem.setText("Show Codex Sessions Not in Chat DB");
            showExternalItem.setSelection(showExternal);
            showExternalItem.addListener(SWT.Selection, ev -> {
                showExternal = showExternalItem.getSelection();
                if (showExternal && externalRollouts.isEmpty()) {
                    rescanExternal();
                } else {
                    refresh();
                }
            });

            MenuItem rescanItem = new MenuItem(menu, SWT.PUSH);
            rescanItem.setText(scanning ? "Scanning Codex Sessions..." : "Rescan Codex Sessions");
            rescanItem.setEnabled(!scanning);
            rescanItem.addListener(SWT.Selection, ev -> {
                subapp.invalidateRolloutCache();
                rescanExternal();
            });
        });
    }

    private void openRemoveMultipleDialog(String projectDir) {
        SessionIndex index = subapp.getSessionIndex();
        if (index == null) return;
        List<SessionIndex.SessionEntry> sessions = new ArrayList<>();
        for (SessionIndex.SessionEntry s : index.getSessions()) {
            if (projectDir.equals(s.workingDirectory)) sessions.add(s);
        }
        if (sessions.isEmpty()) return;

        org.eclipse.swt.widgets.Shell dlg = new org.eclipse.swt.widgets.Shell(
                tree.getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        dlg.setText("Remove Sessions: " + Path.of(projectDir).getFileName());
        dlg.setLayout(new org.eclipse.swt.layout.GridLayout(1, false));

        org.eclipse.swt.widgets.Label hint = new org.eclipse.swt.widgets.Label(dlg, SWT.NONE);
        hint.setText("Select sessions to remove (Shift/Ctrl for multiple):");

        org.eclipse.swt.widgets.Table table = new org.eclipse.swt.widgets.Table(
                dlg, SWT.BORDER | SWT.MULTI | SWT.FULL_SELECTION | SWT.V_SCROLL);
        table.setHeaderVisible(true);
        table.setLinesVisible(true);
        table.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.FILL, SWT.FILL, true, true));

        for (String h : new String[]{"#", "Name", "Created"}) {
            new org.eclipse.swt.widgets.TableColumn(table, SWT.NONE).setText(h);
        }

        for (SessionIndex.SessionEntry s : sessions) {
            String created = s.createdAt == null ? ""
                    : (s.createdAt.length() > 16 ? s.createdAt.substring(0, 16) : s.createdAt);
            org.eclipse.swt.widgets.TableItem item = new org.eclipse.swt.widgets.TableItem(table, SWT.NONE);
            item.setText(new String[]{
                    "#" + s.sessionNumber,
                    s.chatName != null ? s.chatName : "",
                    created});
            item.setData(s.sessionId);
        }
        for (org.eclipse.swt.widgets.TableColumn col : table.getColumns()) col.pack();

        org.eclipse.swt.widgets.Composite buttonBar = new org.eclipse.swt.widgets.Composite(dlg, SWT.NONE);
        buttonBar.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.FILL, SWT.CENTER, true, false));
        buttonBar.setLayout(new org.eclipse.swt.layout.GridLayout(3, false));

        org.eclipse.swt.widgets.Button selectAllBtn = new org.eclipse.swt.widgets.Button(buttonBar, SWT.PUSH);
        selectAllBtn.setText("Select All");
        selectAllBtn.addListener(SWT.Selection, e -> table.selectAll());

        org.eclipse.swt.widgets.Button removeBtn = new org.eclipse.swt.widgets.Button(buttonBar, SWT.PUSH);
        removeBtn.setText("Remove");
        removeBtn.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.RIGHT, SWT.CENTER, true, false));
        removeBtn.addListener(SWT.Selection, e -> {
            List<String> ids = new ArrayList<>();
            for (org.eclipse.swt.widgets.TableItem it : table.getSelection()) {
                ids.add((String) it.getData());
            }
            if (ids.isEmpty()) {
                dlg.dispose();
                return;
            }

            org.eclipse.swt.widgets.MessageBox confirm = new org.eclipse.swt.widgets.MessageBox(
                    dlg, SWT.ICON_WARNING | SWT.OK | SWT.CANCEL);
            confirm.setText("Remove Sessions");
            confirm.setMessage("Remove " + ids.size() + " session" + (ids.size() == 1 ? "" : "s")
                    + "? Their files will be deleted from disk.");
            if (confirm.open() != SWT.OK) return;

            subapp.removeSessions(ids);
            dlg.dispose();
        });

        org.eclipse.swt.widgets.Button cancelBtn = new org.eclipse.swt.widgets.Button(buttonBar, SWT.PUSH);
        cancelBtn.setText("Cancel");
        cancelBtn.addListener(SWT.Selection, e -> dlg.dispose());

        dlg.setSize(640, 420);
        var parentBounds = tree.getShell().getBounds();
        var dlgSize = dlg.getSize();
        dlg.setLocation(
                parentBounds.x + (parentBounds.width - dlgSize.x) / 2,
                parentBounds.y + (parentBounds.height - dlgSize.y) / 2);
        dlg.open();
    }

    private void updateFonts() {
        FontData appFd = getApp().getAppFontDataCfg().toFontData();

        if (treeFont != null && !treeFont.isDisposed()) treeFont.dispose();
        if (boldFont != null && !boldFont.isDisposed()) boldFont.dispose();

        treeFont = Global_UI_Utils.createFont(appFd);
        FontData boldFd = new FontData(appFd.getName(), appFd.getHeight(), appFd.getStyle() | SWT.BOLD);
        boldFont = Global_UI_Utils.createFont(boldFd);

        tree.setFont(treeFont);
    }

    @Override
    public void onAppConfigChanged() {
        if (tree == null || tree.isDisposed()) return;
        updateFonts();
        refresh();
    }

    public void refresh() {
        if (tree == null || tree.isDisposed()) return;

        if (tree.getItemCount() > 0) captureState();

        tree.setRedraw(false);
        try {
            tree.removeAll();
            buildTree();
            applyStateToTree();
        } finally {
            tree.setRedraw(true);
        }
    }

    private void buildTree() {
        SessionIndex index = subapp.getSessionIndex();
        if (index == null) return;

        List<SessionIndex.SessionEntry> sessions = index.getSessions();

        Map<String, List<SessionIndex.SessionEntry>> byDir = new LinkedHashMap<>();
        for (String dir : index.getKnownDirectories()) {
            byDir.put(dir, new ArrayList<>());
        }
        for (SessionIndex.SessionEntry entry : sessions) {
            byDir.computeIfAbsent(entry.workingDirectory, k -> new ArrayList<>()).add(entry);
        }

        // External rollouts group under an existing project node when their cwd matches one
        // (Codex records its own spelling of the path, so compare normalized), otherwise they
        // introduce a project node of their own.
        Map<String, List<CodexTranscriptReader.RolloutInfo>> externalByDir = new LinkedHashMap<>();
        if (showExternal && !externalRollouts.isEmpty()) {
            Map<String, String> canonical = new LinkedHashMap<>();
            for (String dir : byDir.keySet()) {
                canonical.put(dirKey(dir), dir);
            }
            for (CodexTranscriptReader.RolloutInfo info : externalRollouts) {
                String key = canonical.computeIfAbsent(dirKey(info.cwd()), k -> info.cwd());
                byDir.computeIfAbsent(key, k -> new ArrayList<>());
                externalByDir.computeIfAbsent(key, k -> new ArrayList<>()).add(info);
            }
        }

        List<String> dirs = new ArrayList<>(byDir.keySet());
        if (dirs.isEmpty()) return;

        String sep = dirs.get(0).contains("/") ? "/" : "\\";
        String[][] splitDirs = new String[dirs.size()][];
        for (int i = 0; i < dirs.size(); i++) {
            splitDirs[i] = dirs.get(i).split("[/\\\\]");
        }

        int commonLen = splitDirs[0].length;
        for (int i = 1; i < splitDirs.length; i++) {
            commonLen = Math.min(commonLen, splitDirs[i].length);
            for (int j = 0; j < commonLen; j++) {
                if (!splitDirs[0][j].equals(splitDirs[i][j])) {
                    commonLen = j;
                    break;
                }
            }
        }
        if (commonLen > 0) commonLen--; // show one level above divergence

        String rootLabel = String.join(sep, java.util.Arrays.copyOf(splitDirs[0], commonLen + 1));

        TreeItem rootItem = new TreeItem(tree, SWT.NONE);
        rootItem.setText(rootLabel);
        rootItem.setData("nodeKey", "path:" + rootLabel);

        for (int i = 0; i < dirs.size(); i++) {
            String dir = dirs.get(i);
            String[] segments = splitDirs[i];

            TreeItem parent = rootItem;
            String acc = rootLabel;
            for (int j = commonLen + 1; j < segments.length; j++) {
                acc = acc + sep + segments[j];
                parent = findOrCreateChild(parent, segments[j], "path:" + acc);
            }

            parent.setFont(boldFont);
            parent.setData("dir", dir);

            for (SessionIndex.SessionEntry session : byDir.get(dir)) {
                TreeItem sessionItem = new TreeItem(parent, SWT.NONE);
                String dateTime = session.createdAt;
                if (dateTime.length() > 16) dateTime = dateTime.substring(0, 16);
                sessionItem.setText("#" + session.sessionNumber + "  " + session.chatName + "    " + dateTime);
                sessionItem.setData("sessionId", session.sessionId);
                sessionItem.setData("chatName", session.chatName);
                sessionItem.setData("nodeKey", "session:" + session.sessionId);
            }

            for (CodexTranscriptReader.RolloutInfo info : externalByDir.getOrDefault(dir, List.of())) {
                TreeItem rolloutItem = new TreeItem(parent, SWT.NONE);
                rolloutItem.setText("[ext]  " + externalLabel(info));
                rolloutItem.setData("rollout", info);
                rolloutItem.setData("nodeKey", "rollout:" + info.sessionId());
            }
        }
    }

    /** Case- and separator-insensitive project key, for matching Codex's cwd against ours. */
    private static String dirKey(String dir) {
        if (dir == null) return "";
        try {
            return Path.of(dir).toAbsolutePath().normalize().toString().toLowerCase();
        } catch (Exception e) {
            return dir.toLowerCase();
        }
    }

    /** Tree label for a rollout we have not adopted: its first message, then when it started. */
    private static String externalLabel(CodexTranscriptReader.RolloutInfo info) {
        String title = info.title() != null && !info.title().isBlank()
                ? info.title() : "(no messages)";
        return title + "    " + info.startedAt();
    }

    // =========================================================================
    // External Codex sessions
    // =========================================================================

    /**
     * Re-read Codex's own sessions folder on a background thread and rebuild the tree when it
     * finishes. The scan opens every rollout's {@code session_meta} line, which can be hundreds
     * of KB apiece, so it must never run on the SWT thread. A scan already in flight wins; a
     * second request is dropped rather than queued.
     */
    public void rescanExternal() {
        if (scanning || tree == null || tree.isDisposed()) return;
        // Grabbed here, on the UI thread: getDisplay() throws once the widget is disposed, and
        // the worker must still be able to clear the in-flight flag if that happens mid-scan.
        final org.eclipse.swt.widgets.Display display = getDisplay();
        scanning = true;
        Thread worker = new Thread(() -> {
            List<CodexTranscriptReader.RolloutInfo> found;
            try {
                found = subapp.listExternalRollouts();
            } catch (Exception e) {
                log.error("Failed to scan Codex sessions folder", e);
                found = List.of();
            }
            final List<CodexTranscriptReader.RolloutInfo> result = found;
            if (display.isDisposed()) {
                scanning = false;
                return;
            }
            display.asyncExec(() -> {
                scanning = false;
                if (isDisposed()) return;
                externalRollouts = result;
                log.info("Codex sessions folder: {} session(s) not in the chat DB", result.size());
                refresh();
            });
        }, "codex-rollout-scan");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Adopt an external rollout and open it as a live session, after checking the two things
     * that make resuming it a bad idea: a working directory that no longer exists, and a file
     * that looks like it is being written by another Codex process right now.
     */
    private void openExternalRollout(CodexTranscriptReader.RolloutInfo info) {
        boolean cwdExists;
        try {
            cwdExists = Files.isDirectory(Path.of(info.cwd()));
        } catch (Exception e) {
            cwdExists = false;
        }
        if (!cwdExists) {
            org.eclipse.swt.widgets.MessageBox mb = new org.eclipse.swt.widgets.MessageBox(
                    getShell(), SWT.ICON_WARNING | SWT.OK);
            mb.setText("Open Codex Session");
            mb.setMessage("This session's working directory no longer exists:\n" + info.cwd()
                    + "\n\nCodex cannot be resumed there.");
            mb.open();
            return;
        }

        if (recentlyModified(info.file())) {
            org.eclipse.swt.widgets.MessageBox mb = new org.eclipse.swt.widgets.MessageBox(
                    getShell(), SWT.ICON_WARNING | SWT.OK | SWT.CANCEL);
            mb.setText("Session May Be Active");
            mb.setMessage("This session was written to in the last minute, so it is probably open"
                    + " in another Codex process.\n\nResuming it here would give one transcript"
                    + " file two writers. Open it anyway?");
            if (mb.open() != SWT.OK) return;
        }

        if (subapp.adoptAndOpen(info) == null) return;

        // It is ours now: drop it from the external list so it stops appearing twice.
        externalRollouts = new ArrayList<>(externalRollouts);
        externalRollouts.remove(info);
        refresh();
    }

    private static boolean recentlyModified(Path file) {
        try {
            long age = System.currentTimeMillis() - Files.getLastModifiedTime(file).toMillis();
            return age >= 0 && age < ACTIVE_ROLLOUT_WINDOW_MS;
        } catch (Exception e) {
            return false;
        }
    }

    private TreeItem findOrCreateChild(TreeItem parent, String name, String nodeKey) {
        for (TreeItem child : parent.getItems()) {
            if (name.equals(child.getText())) return child;
        }
        TreeItem child = new TreeItem(parent, SWT.NONE);
        child.setText(name);
        child.setData("nodeKey", nodeKey);
        return child;
    }

    // =========================================================================
    // Scroll + expansion state (kept across rebuilds, persisted when pinned)
    // =========================================================================

    private static String nodeKey(TreeItem item) {
        return item != null ? (String) item.getData("nodeKey") : null;
    }

    private void captureState() {
        for (TreeItem item : tree.getItems()) {
            captureExpansion(item);
        }
        savedTopKey = nodeKey(tree.getTopItem());
    }

    private void captureExpansion(TreeItem item) {
        if (item.getItemCount() > 0) {
            String key = nodeKey(item);
            if (key != null) {
                if (item.getExpanded()) collapsedKeys.remove(key);
                else collapsedKeys.add(key);
            }
            for (TreeItem child : item.getItems()) {
                captureExpansion(child);
            }
        }
    }

    private void applyStateToTree() {
        for (TreeItem item : tree.getItems()) {
            applyExpansion(item);
        }
        initialBuildDone = true;
        restoreTop();
    }

    private void applyExpansion(TreeItem item) {
        if (item.getItemCount() > 0) {
            String key = nodeKey(item);
            boolean expanded = !initialBuildDone || key == null || !collapsedKeys.contains(key);
            item.setExpanded(expanded);
            for (TreeItem child : item.getItems()) {
                applyExpansion(child);
            }
        }
    }

    private void restoreTop() {
        if (savedTopKey == null) return;
        TreeItem match = findByKey(tree.getItems(), savedTopKey);
        if (match != null) tree.setTopItem(match);
    }

    private TreeItem findByKey(TreeItem[] items, String key) {
        for (TreeItem item : items) {
            if (key.equals(nodeKey(item))) return item;
            TreeItem child = findByKey(item.getItems(), key);
            if (child != null) return child;
        }
        return null;
    }

    @Override
    public ObjectNode getPersistenceSuffix() {
        if (tree != null && !tree.isDisposed() && tree.getItemCount() > 0) {
            captureState();
        }
        ObjectNode node = mapper.createObjectNode();
        ArrayNode collapsed = node.putArray("collapsed");
        for (String key : collapsedKeys) collapsed.add(key);
        if (savedTopKey != null) node.put("topKey", savedTopKey);
        node.put("showExternal", showExternal);
        return node;
    }

    @Override
    public void loadPersistenceSuffix(ObjectNode suffix) {
        if (suffix == null) return;
        collapsedKeys.clear();
        JsonNode collapsed = suffix.path("collapsed");
        if (collapsed.isArray()) {
            for (JsonNode key : collapsed) collapsedKeys.add(key.asText());
        }
        savedTopKey = suffix.path("topKey").asText(null);
        showExternal = suffix.path("showExternal").asBoolean(showExternal);
        initialBuildDone = true;
        if (tree != null && !tree.isDisposed() && tree.getItemCount() > 0) {
            applyStateToTree();
        }
    }

    // =========================================================================
    // Export
    // =========================================================================

    /**
     * Export a session's conversation to Markdown, sourced from Codex's rollout (same data as
     * the Transcript tab). Needs the Codex session id recorded in the session header.
     */
    private void exportSessionAsMarkdown(SessionIndex.SessionEntry entry) {
        String codexId = subapp.readCodexSessionId(entry);
        Path jsonl = codexId != null ? CodexTranscriptReader.locate(subapp.resolvedCodexHome(), codexId) : null;
        if (jsonl == null) {
            org.eclipse.swt.widgets.MessageBox mb =
                    new org.eclipse.swt.widgets.MessageBox(getShell(), SWT.ICON_INFORMATION | SWT.OK);
            mb.setText("Export Transcript");
            mb.setMessage(codexId == null
                    ? "No Codex session id is recorded for this session."
                    : "No Codex transcript found for session " + codexId + ".");
            mb.open();
            return;
        }

        Path cwd = entry.workingDirectory != null ? Path.of(entry.workingDirectory) : null;
        Path defaultDir = (cwd != null) ? cwd : subapp.getChatsDir();
        ExportChoice choice = promptExport(defaultDir, defaultExportFileName(entry.chatName));
        if (choice == null) return;

        try {
            List<CcTranscriptReader.Entry> entries =
                    CodexTranscriptReader.parseFrom(jsonl, 0, false).entries();
            String exportedAt = LocalDateTime.now().format(Globals.TIMESTAMP_FORMAT);
            String md = CcTranscriptMarkdown.render(entries, choice.includeToolResults(),
                    entry.chatName, entry.workingDirectory, codexId, entry.model, exportedAt, "Codex");
            Files.writeString(choice.target(), md, StandardCharsets.UTF_8);
            log.info("Exported Codex UI session '{}' ({}) to {}", entry.chatName, codexId, choice.target());
        } catch (IOException ex) {
            log.error("Failed to export transcript for session {}", entry.sessionId, ex);
            org.eclipse.swt.widgets.MessageBox mb =
                    new org.eclipse.swt.widgets.MessageBox(getShell(), SWT.ICON_ERROR | SWT.OK);
            mb.setText("Export Failed");
            mb.setMessage("Could not export the transcript:\n" + ex.getMessage());
            mb.open();
        }
    }

    private record ExportChoice(Path target, boolean includeToolResults) {}

    private ExportChoice promptExport(Path defaultDir, String defaultName) {
        org.eclipse.swt.widgets.Shell dlg = new org.eclipse.swt.widgets.Shell(
                getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
        dlg.setText("Export Transcript as Markdown");
        dlg.setLayout(new org.eclipse.swt.layout.GridLayout(3, false));

        org.eclipse.swt.widgets.Button cb = new org.eclipse.swt.widgets.Button(dlg, SWT.CHECK);
        cb.setText("Include tool results");
        cb.setSelection(false);
        org.eclipse.swt.layout.GridData cbData =
                new org.eclipse.swt.layout.GridData(SWT.FILL, SWT.CENTER, true, false);
        cbData.horizontalSpan = 3;
        cb.setLayoutData(cbData);

        new org.eclipse.swt.widgets.Label(dlg, SWT.NONE).setText("File:");
        org.eclipse.swt.widgets.Text fileField = new org.eclipse.swt.widgets.Text(dlg, SWT.BORDER);
        org.eclipse.swt.layout.GridData fieldData =
                new org.eclipse.swt.layout.GridData(SWT.FILL, SWT.CENTER, true, false);
        fieldData.widthHint = 380;
        fileField.setLayoutData(fieldData);
        fileField.setText(defaultDir.resolve(defaultName).toString());

        org.eclipse.swt.widgets.Button browseBtn = new org.eclipse.swt.widgets.Button(dlg, SWT.PUSH);
        browseBtn.setText("...");
        browseBtn.addListener(SWT.Selection, e -> {
            org.eclipse.swt.widgets.FileDialog fd =
                    new org.eclipse.swt.widgets.FileDialog(dlg, SWT.SAVE);
            fd.setText("Export Transcript as Markdown");
            fd.setFilterExtensions(new String[]{"*.md", "*.*"});
            fd.setOverwrite(true);
            try {
                Path cur = Path.of(fileField.getText().isBlank() ? defaultName : fileField.getText());
                if (cur.getParent() != null) fd.setFilterPath(cur.getParent().toString());
                fd.setFileName(cur.getFileName() != null ? cur.getFileName().toString() : defaultName);
            } catch (java.nio.file.InvalidPathException ignored) {
                fd.setFilterPath(defaultDir.toString());
                fd.setFileName(defaultName);
            }
            String chosen = fd.open();
            if (chosen != null) fileField.setText(chosen);
        });

        org.eclipse.swt.widgets.Composite bar = new org.eclipse.swt.widgets.Composite(dlg, SWT.NONE);
        org.eclipse.swt.layout.GridData barData =
                new org.eclipse.swt.layout.GridData(SWT.RIGHT, SWT.CENTER, true, false);
        barData.horizontalSpan = 3;
        bar.setLayoutData(barData);
        bar.setLayout(new org.eclipse.swt.layout.GridLayout(2, true));

        org.eclipse.swt.widgets.Button exportBtn = new org.eclipse.swt.widgets.Button(bar, SWT.PUSH);
        exportBtn.setText("Export");
        exportBtn.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.FILL, SWT.CENTER, true, false));
        org.eclipse.swt.widgets.Button cancelBtn = new org.eclipse.swt.widgets.Button(bar, SWT.PUSH);
        cancelBtn.setText("Cancel");
        cancelBtn.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.FILL, SWT.CENTER, true, false));

        final ExportChoice[] result = {null};
        exportBtn.addListener(SWT.Selection, e -> {
            String p = fileField.getText().trim();
            if (p.isEmpty()) {
                org.eclipse.swt.widgets.MessageBox mb =
                        new org.eclipse.swt.widgets.MessageBox(dlg, SWT.ICON_WARNING | SWT.OK);
                mb.setText("Export Transcript");
                mb.setMessage("Please choose a file name.");
                mb.open();
                return;
            }
            Path target;
            try {
                target = Path.of(p);
                if (!target.isAbsolute()) target = defaultDir.resolve(p);
            } catch (java.nio.file.InvalidPathException ipe) {
                org.eclipse.swt.widgets.MessageBox mb =
                        new org.eclipse.swt.widgets.MessageBox(dlg, SWT.ICON_WARNING | SWT.OK);
                mb.setText("Export Transcript");
                mb.setMessage("Invalid file path.");
                mb.open();
                return;
            }
            result[0] = new ExportChoice(target, cb.getSelection());
            dlg.dispose();
        });
        cancelBtn.addListener(SWT.Selection, e -> { result[0] = null; dlg.dispose(); });

        dlg.setDefaultButton(exportBtn);
        dlg.pack();
        var pb = getShell().getBounds();
        var ds = dlg.getSize();
        dlg.setLocation(pb.x + (pb.width - ds.x) / 2, pb.y + (pb.height - ds.y) / 2);
        dlg.open();

        org.eclipse.swt.widgets.Display display = getShell().getDisplay();
        while (!dlg.isDisposed()) {
            if (!display.readAndDispatch()) display.sleep();
        }
        return result[0];
    }

    private static String defaultExportFileName(String chatName) {
        String base = (chatName == null || chatName.isBlank()) ? "transcript" : chatName;
        base = base.replaceAll("[^A-Za-z0-9._-]", "_");
        return base + "_" + LocalDateTime.now().format(Globals.FILENAME_TIMESTAMP_FORMAT) + ".md";
    }

    // =========================================================================
    // Dialogs
    // =========================================================================

    private void openRenameDialog(String sessionId, String currentName) {
        org.eclipse.swt.widgets.Shell dlg = new org.eclipse.swt.widgets.Shell(
                tree.getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
        dlg.setText("Rename Chat");
        dlg.setLayout(new org.eclipse.swt.layout.GridLayout(1, false));

        org.eclipse.swt.widgets.Text textWidget = new org.eclipse.swt.widgets.Text(
                dlg, SWT.BORDER | SWT.SINGLE);
        textWidget.setText(currentName != null ? currentName : "");
        textWidget.selectAll();
        textWidget.setLayoutData(new org.eclipse.swt.layout.GridData(
                SWT.FILL, SWT.CENTER, true, false));

        org.eclipse.swt.widgets.Button okBtn = new org.eclipse.swt.widgets.Button(dlg, SWT.PUSH);
        okBtn.setText("OK");
        okBtn.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.RIGHT, SWT.CENTER, false, false));
        okBtn.addListener(SWT.Selection, ev -> {
            String newName = textWidget.getText().trim();
            if (!newName.isEmpty()) {
                subapp.renameSession(sessionId, newName);
            }
            dlg.dispose();
        });
        dlg.setDefaultButton(okBtn);
        dlg.pack();
        dlg.setMinimumSize(300, 100);
        if (dlg.getSize().x < 300) dlg.setSize(300, dlg.getSize().y);
        var parentBounds = tree.getShell().getBounds();
        var dlgSize = dlg.getSize();
        dlg.setLocation(
                parentBounds.x + (parentBounds.width - dlgSize.x) / 2,
                parentBounds.y + (parentBounds.height - dlgSize.y) / 2);
        dlg.open();
    }

    /** Picker for the project's default initial prompt: "(none)" + the project library's names. */
    private void openDefaultInitialPromptPicker(String workingDirectory) {
        SessionIndex index = subapp.getSessionIndex();
        if (index == null) return;
        Map<String, String> prompts = index.getInitialPrompts(workingDirectory);
        if (prompts == null || prompts.isEmpty()) return;
        List<String> names = new ArrayList<>(prompts.keySet());
        String currentDefault = index.getDefaultInitialPromptName(workingDirectory);

        org.eclipse.swt.widgets.Shell dlg = new org.eclipse.swt.widgets.Shell(
                tree.getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
        dlg.setText("Default Initial Prompt for " + Path.of(workingDirectory).getFileName());
        dlg.setLayout(new org.eclipse.swt.layout.GridLayout(1, false));

        org.eclipse.swt.widgets.List listWidget = new org.eclipse.swt.widgets.List(
                dlg, SWT.BORDER | SWT.SINGLE);
        listWidget.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.FILL, SWT.FILL, true, true));
        listWidget.add("(none)");
        for (String n : names) listWidget.add(n);

        if (currentDefault != null) {
            int idx = names.indexOf(currentDefault);
            if (idx >= 0) listWidget.select(idx + 1);
        } else {
            listWidget.select(0);
        }

        org.eclipse.swt.widgets.Button okBtn = new org.eclipse.swt.widgets.Button(dlg, SWT.PUSH);
        okBtn.setText("OK");
        okBtn.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.RIGHT, SWT.CENTER, false, false));
        okBtn.addListener(SWT.Selection, ev -> {
            int sel = listWidget.getSelectionIndex();
            if (sel == 0) {
                index.clearDefaultInitialPromptName(workingDirectory);
            } else if (sel > 0) {
                index.setDefaultInitialPromptName(workingDirectory, names.get(sel - 1));
            }
            dlg.dispose();
        });

        dlg.setDefaultButton(okBtn);
        dlg.pack();
        dlg.setMinimumSize(250, 200);
        dlg.setSize(250, 200);
        var parentBounds = tree.getShell().getBounds();
        var dlgSize = dlg.getSize();
        dlg.setLocation(
                parentBounds.x + (parentBounds.width - dlgSize.x) / 2,
                parentBounds.y + (parentBounds.height - dlgSize.y) / 2);
        dlg.open();
    }

    /** Manager for the project's initial prompt library (same dialog as HR's prompts). */
    private void openEditInitialPromptsDialog(String workingDirectory) {
        SessionIndex index = subapp.getSessionIndex();
        if (index == null) return;
        Map<String, String> current = index.getInitialPrompts(workingDirectory);

        PromptLibraryDialog dialog = new PromptLibraryDialog(tree.getShell(),
                current != null ? current : new LinkedHashMap<>(),
                "Initial Prompts — " + Path.of(workingDirectory).getFileName(),
                "Initial Prompt");
        if (!dialog.open()) return;

        index.setInitialPrompts(workingDirectory, dialog.getResult());

        String def = index.getDefaultInitialPromptName(workingDirectory);
        if (def != null) {
            String renamed = dialog.getRenames().get(def);
            if (renamed != null) {
                index.setDefaultInitialPromptName(workingDirectory, renamed);
            } else if (!dialog.getResult().containsKey(def)) {
                index.clearDefaultInitialPromptName(workingDirectory);
            }
        }
    }

    private void openDefaultMcpDirsDialog(String workingDirectory, List<String> currentDirs) {
        org.eclipse.swt.widgets.Shell dlg = new org.eclipse.swt.widgets.Shell(
                tree.getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        dlg.setText("Default MCP Dirs for " + Path.of(workingDirectory).getFileName());
        dlg.setLayout(new org.eclipse.swt.layout.GridLayout(1, false));

        org.eclipse.swt.widgets.List listWidget = new org.eclipse.swt.widgets.List(
                dlg, SWT.BORDER | SWT.SINGLE | SWT.V_SCROLL);
        listWidget.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.FILL, SWT.FILL, true, true));
        for (String d : currentDirs) listWidget.add(d);

        org.eclipse.swt.widgets.Composite addRemoveBar =
                new org.eclipse.swt.widgets.Composite(dlg, SWT.NONE);
        addRemoveBar.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.LEFT, SWT.CENTER, false, false));
        addRemoveBar.setLayout(new org.eclipse.swt.layout.GridLayout(2, false));

        org.eclipse.swt.widgets.Button addBtn =
                new org.eclipse.swt.widgets.Button(addRemoveBar, SWT.PUSH);
        addBtn.setText("Add Directory...");
        addBtn.addListener(SWT.Selection, ev -> {
            DirectoryDialog dd = new DirectoryDialog(dlg);
            dd.setMessage("Select directory to add");
            String selected = dd.open();
            if (selected != null && Files.isDirectory(Path.of(selected))) {
                for (String existing : listWidget.getItems()) {
                    if (existing.equals(selected)) return;
                }
                listWidget.add(selected);
            }
        });

        org.eclipse.swt.widgets.Button removeBtn =
                new org.eclipse.swt.widgets.Button(addRemoveBar, SWT.PUSH);
        removeBtn.setText("Remove");
        removeBtn.addListener(SWT.Selection, ev -> {
            int sel = listWidget.getSelectionIndex();
            if (sel >= 0) listWidget.remove(sel);
        });

        org.eclipse.swt.widgets.Composite buttonBar =
                new org.eclipse.swt.widgets.Composite(dlg, SWT.NONE);
        buttonBar.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.RIGHT, SWT.CENTER, false, false));
        buttonBar.setLayout(new org.eclipse.swt.layout.GridLayout(3, false));

        org.eclipse.swt.widgets.Button okBtn =
                new org.eclipse.swt.widgets.Button(buttonBar, SWT.PUSH);
        okBtn.setText("OK");
        okBtn.addListener(SWT.Selection, ev -> {
            SessionIndex idx = subapp.getSessionIndex();
            if (idx != null) {
                String[] items = listWidget.getItems();
                if (items.length == 0) {
                    idx.clearDefaultMcpDirs(workingDirectory);
                } else {
                    idx.setDefaultMcpDirs(workingDirectory, java.util.Arrays.asList(items));
                }
            }
            dlg.dispose();
        });

        org.eclipse.swt.widgets.Button clearBtn =
                new org.eclipse.swt.widgets.Button(buttonBar, SWT.PUSH);
        clearBtn.setText("Clear");
        clearBtn.addListener(SWT.Selection, ev -> {
            SessionIndex idx = subapp.getSessionIndex();
            if (idx != null) idx.clearDefaultMcpDirs(workingDirectory);
            dlg.dispose();
        });

        org.eclipse.swt.widgets.Button cancelBtn =
                new org.eclipse.swt.widgets.Button(buttonBar, SWT.PUSH);
        cancelBtn.setText("Cancel");
        cancelBtn.addListener(SWT.Selection, ev -> dlg.dispose());

        dlg.setDefaultButton(okBtn);
        dlg.pack();
        dlg.setMinimumSize(500, 300);
        dlg.setSize(500, 300);
        var parentBounds = tree.getShell().getBounds();
        var dlgSize = dlg.getSize();
        dlg.setLocation(
                parentBounds.x + (parentBounds.width - dlgSize.x) / 2,
                parentBounds.y + (parentBounds.height - dlgSize.y) / 2);
        dlg.open();
    }

    @Override
    public void dispose() {
        if (treeFont != null && !treeFont.isDisposed()) treeFont.dispose();
        if (boldFont != null && !boldFont.isDisposed()) boldFont.dispose();
        super.dispose();
    }
}
