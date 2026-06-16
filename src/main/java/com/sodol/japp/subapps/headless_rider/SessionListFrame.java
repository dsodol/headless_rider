package com.sodol.japp.subapps.headless_rider;

import com.sodol.japp.core.PanelName;
import com.sodol.japp.core.SingletonFrame;
import org.eclipse.swt.SWT;
import com.sodol.japp.core.FontDataCfg;
import com.sodol.japp.core.Global_UI_Utils;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.lang.invoke.MethodHandles;
import org.eclipse.swt.widgets.DirectoryDialog;

import java.io.IOException;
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

import com.sodol.japp.core.Globals;

public class SessionListFrame extends SingletonFrame {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private static final ObjectMapper mapper = new ObjectMapper();

    private final HeadlessRiderSubapp subapp;
    private Tree tree;
    private Font treeFont;
    private Font boldFont;

    // UI state preserved across rebuilds and persisted when pinned.
    // We store the user's *collapsed* nodes (deviation from the default-expanded
    // state) so newly-appearing dirs/sessions stay expanded.
    private final Set<String> collapsedKeys = new HashSet<>();
    private String savedTopKey;
    private boolean initialBuildDone;

    public SessionListFrame(HeadlessRiderSubapp subapp) {
        super(subapp);
        this.subapp = subapp;
        createContent();
    }

    @Override
    public String getTitle() {
        return "Sessions";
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

        // Recalculate truncated directory labels on resize
        tree.addListener(SWT.Resize, e -> updateDirectoryLabels());

        // Track the user's collapse/expand choices live, keyed by stable node key.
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
            String sessionId = (String) item.getData("sessionId");
            if (sessionId == null) return;

            subapp.openSession(sessionId);
        });

        // Context menu
        Menu menu = new Menu(tree);
        tree.setMenu(menu);

        menu.addListener(SWT.Show, e -> {
            // Clear old items
            for (MenuItem mi : menu.getItems()) {
                mi.dispose();
            }

            TreeItem[] selection = tree.getSelection();
            TreeItem item = selection.length > 0 ? selection[0] : null;

            String sessionId = item != null ? (String) item.getData("sessionId") : null;
            String dir = item != null ? (String) item.getData("dir") : null;

            // "Open with ..." — only on session items; pick the runner explicitly.
            if (sessionId != null) {
                String capturedOpenId = sessionId;
                MenuItem openHrItem = new MenuItem(menu, SWT.PUSH);
                openHrItem.setText("Open with HR frame");
                openHrItem.addListener(SWT.Selection, ev -> subapp.openSession(capturedOpenId, SessionKind.HR));

                MenuItem openCcItem = new MenuItem(menu, SWT.PUSH);
                openCcItem.setText("Open with CC UI frame");
                openCcItem.addListener(SWT.Selection, ev -> subapp.openSession(capturedOpenId, SessionKind.CC_UI));
            }

            // "Rename..." — only on session items
            if (sessionId != null) {
                MenuItem renameItem = new MenuItem(menu, SWT.PUSH);
                renameItem.setText("Rename...");
                String currentName = item.getData("chatName") != null
                        ? (String) item.getData("chatName") : "";
                String capturedSessionId = sessionId;
                renameItem.addListener(SWT.Selection, ev -> openRenameDialog(capturedSessionId, currentName));
            }

            // "Remove" — only on session items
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

            // "Export as Markdown..." — only on CC UI sessions; sourced from the CC transcript.
            if (sessionId != null) {
                SessionIndex idx = subapp.getSessionIndex();
                SessionIndex.SessionEntry entry = idx != null ? idx.findBySessionId(sessionId) : null;
                if (entry != null && SessionKind.CC_UI.key.equals(entry.kind)) {
                    MenuItem exportItem = new MenuItem(menu, SWT.PUSH);
                    exportItem.setText("Export as Markdown...");
                    exportItem.addListener(SWT.Selection, ev -> exportSessionAsMarkdown(entry));
                }
            }

            // "Set Default Prompt..." — only on directory nodes
            if (dir != null) {
                MenuItem promptItem = new MenuItem(menu, SWT.PUSH);
                SessionIndex index = subapp.getSessionIndex();
                String currentDefault = index != null ? index.getDefaultPrompt(dir) : null;
                promptItem.setText("Set Default Prompt..." + (currentDefault != null ? " [" + currentDefault + "]" : ""));
                String capturedDir = dir;
                promptItem.addListener(SWT.Selection, ev -> {
                    SystemPromptLibrary lib = subapp.getPromptLibrary();
                    if (lib == null) return;
                    List<String> names = new ArrayList<>(lib.getPrompts().keySet());
                    if (names.isEmpty()) return;

                    // Simple list dialog using a popup shell
                    org.eclipse.swt.widgets.Shell dlg = new org.eclipse.swt.widgets.Shell(
                            tree.getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
                    dlg.setText("Default Prompt for " + Path.of(capturedDir).getFileName());
                    dlg.setLayout(new org.eclipse.swt.layout.GridLayout(1, false));

                    org.eclipse.swt.widgets.List listWidget = new org.eclipse.swt.widgets.List(
                            dlg, SWT.BORDER | SWT.SINGLE);
                    listWidget.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.FILL, SWT.FILL, true, true));
                    listWidget.add("(none)");
                    for (String n : names) listWidget.add(n);

                    // Pre-select current default
                    if (currentDefault != null) {
                        int idx = names.indexOf(currentDefault);
                        if (idx >= 0) listWidget.select(idx + 1); // +1 for "(none)"
                    } else {
                        listWidget.select(0);
                    }

                    org.eclipse.swt.widgets.Button okBtn = new org.eclipse.swt.widgets.Button(dlg, SWT.PUSH);
                    okBtn.setText("OK");
                    okBtn.setLayoutData(new org.eclipse.swt.layout.GridData(SWT.RIGHT, SWT.CENTER, false, false));
                    okBtn.addListener(SWT.Selection, ev2 -> {
                        int sel = listWidget.getSelectionIndex();
                        if (sel == 0) {
                            // "(none)" selected — remove default
                            subapp.getSessionIndex().clearDefaultPrompt(capturedDir);
                        } else if (sel > 0) {
                            subapp.getSessionIndex().setDefaultPrompt(capturedDir, names.get(sel - 1));
                        }
                        dlg.dispose();
                    });

                    dlg.pack();
                    dlg.setMinimumSize(250, 200);
                    dlg.setSize(250, 200);
                    var parentBounds = tree.getShell().getBounds();
                    var dlgSize = dlg.getSize();
                    dlg.setLocation(
                            parentBounds.x + (parentBounds.width - dlgSize.x) / 2,
                            parentBounds.y + (parentBounds.height - dlgSize.y) / 2);
                    dlg.open();
                });
            }

            // "Set Default Initial Prompt..." — only on directory nodes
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

            // "Edit Initial Prompts..." — only on directory nodes
            if (dir != null) {
                MenuItem editInitialItem = new MenuItem(menu, SWT.PUSH);
                editInitialItem.setText("Edit Initial Prompts...");
                String capturedDir2b = dir;
                editInitialItem.addListener(SWT.Selection,
                        ev -> openEditInitialPromptsDialog(capturedDir2b));
            }

            // "Set Default MCP Dirs..." — only on directory nodes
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

            // Determine default directory
            Path defaultDir = null;
            if (dir != null) {
                defaultDir = Path.of(dir);
            } else if (sessionId != null && item.getParentItem() != null) {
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

        // Snapshot the live scroll/expansion state before tearing the tree down.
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

        // Group sessions by working directory
        Map<String, List<SessionIndex.SessionEntry>> byDir = new LinkedHashMap<>();
        for (String dir : index.getKnownDirectories()) {
            byDir.put(dir, new ArrayList<>());
        }
        for (SessionIndex.SessionEntry entry : sessions) {
            byDir.computeIfAbsent(entry.workingDirectory, k -> new ArrayList<>()).add(entry);
        }

        // Build hierarchical tree from path segments
        List<String> dirs = new ArrayList<>(byDir.keySet());
        if (dirs.isEmpty()) return;

        // Find common prefix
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
        // Keep at least some common prefix visible as root
        if (commonLen > 0) commonLen--; // show one level above divergence

        // Root label: the common prefix
        String rootLabel = String.join(sep, java.util.Arrays.copyOf(splitDirs[0], commonLen + 1));

        TreeItem rootItem = new TreeItem(tree, SWT.NONE);
        rootItem.setText(rootLabel);
        rootItem.setData("nodeKey", "path:" + rootLabel);

        // Build subtree for each project directory
        for (int i = 0; i < dirs.size(); i++) {
            String dir = dirs.get(i);
            String[] segments = splitDirs[i];

            // Find/create path from commonLen+1 to the end, keying each node by
            // its accumulated path so it survives a rebuild.
            TreeItem parent = rootItem;
            String acc = rootLabel;
            for (int j = commonLen + 1; j < segments.length; j++) {
                acc = acc + sep + segments[j];
                parent = findOrCreateChild(parent, segments[j], "path:" + acc);
            }

            // This is the project node
            parent.setFont(boldFont);
            parent.setData("dir", dir);

            // Add sessions
            for (SessionIndex.SessionEntry session : byDir.get(dir)) {
                TreeItem sessionItem = new TreeItem(parent, SWT.NONE);
                String dateTime = session.createdAt;
                if (dateTime.length() > 16) dateTime = dateTime.substring(0, 16);
                sessionItem.setText("#" + session.sessionNumber + "  " + session.chatName + "    " + dateTime);
                sessionItem.setData("sessionId", session.sessionId);
                sessionItem.setData("chatName", session.chatName);
                sessionItem.setData("nodeKey", "session:" + session.sessionId);
            }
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

    /** Snapshot which structural nodes are collapsed and which node is at the top. */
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

    /** Apply remembered expansion to the freshly-built tree, then restore scroll. */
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
            // First ever build expands everything (current feel); afterwards honor
            // the user's collapses. Unknown (new) nodes default to expanded.
            boolean expanded = !initialBuildDone || key == null || !collapsedKeys.contains(key);
            item.setExpanded(expanded);
            for (TreeItem child : item.getItems()) {
                applyExpansion(child);
            }
        }
    }

    /** Restore the viewport to the saved top node when it still exists. */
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
        // Honor the restored collapse set rather than expand-all on first build.
        initialBuildDone = true;
        if (tree != null && !tree.isDisposed() && tree.getItemCount() > 0) {
            applyStateToTree();
        }
    }

    private void updateDirectoryLabels() {
        // No-op: hierarchical tree uses short segment names, no truncation needed
    }

    /**
     * Export a CC UI session's conversation to a Markdown file, sourced from Claude Code's own
     * transcript JSONL (same data as the Transcript tab). Tool results are excluded unless the
     * user opts in. Offered only for CC_UI-kind sessions (see the context-menu wiring).
     */
    private void exportSessionAsMarkdown(SessionIndex.SessionEntry entry) {
        Path cwd = entry.workingDirectory != null ? Path.of(entry.workingDirectory) : null;
        Path jsonl = CcTranscriptReader.locate(subapp.resolvedClaudeDataDir(), cwd, entry.sessionId);
        if (jsonl == null) {
            org.eclipse.swt.widgets.MessageBox mb =
                    new org.eclipse.swt.widgets.MessageBox(getShell(), SWT.ICON_INFORMATION | SWT.OK);
            mb.setText("Export Transcript");
            mb.setMessage("No Claude Code transcript found for this session.");
            mb.open();
            return;
        }

        Path defaultDir = (cwd != null) ? cwd : subapp.getChatsDir();
        ExportChoice choice = promptExport(defaultDir, defaultExportFileName(entry.chatName));
        if (choice == null) return; // cancelled

        try {
            List<CcTranscriptReader.Entry> entries =
                    CcTranscriptReader.parseFrom(jsonl, 0, false).entries();
            String exportedAt = LocalDateTime.now().format(Globals.TIMESTAMP_FORMAT);
            String md = CcTranscriptMarkdown.render(entries, choice.includeToolResults(),
                    entry.chatName, entry.workingDirectory, entry.sessionId, entry.model, exportedAt);
            Files.writeString(choice.target(), md, StandardCharsets.UTF_8);
            log.info("Exported CC UI session '{}' ({}) to {}", entry.chatName, entry.sessionId, choice.target());
        } catch (IOException ex) {
            log.error("Failed to export transcript for session {}", entry.sessionId, ex);
            org.eclipse.swt.widgets.MessageBox mb =
                    new org.eclipse.swt.widgets.MessageBox(getShell(), SWT.ICON_ERROR | SWT.OK);
            mb.setText("Export Failed");
            mb.setMessage("Could not export the transcript:\n" + ex.getMessage());
            mb.open();
        }
    }

    /** Result of the export dialog: the chosen target file and whether to include tool results. */
    private record ExportChoice(Path target, boolean includeToolResults) {}

    /**
     * Modal export dialog: an "Include tool results" checkbox (default off), a file-name field
     * pre-filled with {@code defaultDir/defaultName}, and a "..." button that opens the native
     * save dialog to pick/replace the path. Returns the choice, or {@code null} if cancelled.
     * A relative path typed into the field is resolved against {@code defaultDir}.
     */
    private ExportChoice promptExport(Path defaultDir, String defaultName) {
        org.eclipse.swt.widgets.Shell dlg = new org.eclipse.swt.widgets.Shell(
                getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
        dlg.setText("Export Transcript as Markdown");
        dlg.setLayout(new org.eclipse.swt.layout.GridLayout(3, false));

        // Include tool results (spans the row)
        org.eclipse.swt.widgets.Button cb = new org.eclipse.swt.widgets.Button(dlg, SWT.CHECK);
        cb.setText("Include tool results");
        cb.setSelection(false);
        org.eclipse.swt.layout.GridData cbData =
                new org.eclipse.swt.layout.GridData(SWT.FILL, SWT.CENTER, true, false);
        cbData.horizontalSpan = 3;
        cb.setLayoutData(cbData);

        // File:  [ path field ]  [ ... ]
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

        // Button bar (Export / Cancel), right-aligned, spanning the row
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

    /** Filename-safe default: {@code <chatName>_<timestamp>.md}. */
    private static String defaultExportFileName(String chatName) {
        String base = (chatName == null || chatName.isBlank()) ? "transcript" : chatName;
        base = base.replaceAll("[^A-Za-z0-9._-]", "_");
        return base + "_" + LocalDateTime.now().format(Globals.FILENAME_TIMESTAMP_FORMAT) + ".md";
    }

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

        // Pre-select current default
        if (currentDefault != null) {
            int idx = names.indexOf(currentDefault);
            if (idx >= 0) listWidget.select(idx + 1); // +1 for "(none)"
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

    /** Manager for the project's initial prompt library (same dialog as system prompts). */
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

        // Follow renames of the project's default; clear it if the entry is gone.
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
                // De-dup; the in-frame editor at HeadlessRiderFrame uses the same rule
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
