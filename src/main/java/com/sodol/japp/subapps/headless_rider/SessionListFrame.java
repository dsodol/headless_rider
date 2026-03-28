package com.sodol.japp.subapps.headless_rider;

import com.sodol.japp.core.PanelName;
import com.sodol.japp.core.SingletonFrame;
import org.eclipse.swt.SWT;
import com.sodol.japp.core.FontDataCfg;
import com.sodol.japp.core.Global_UI_Utils;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.graphics.GC;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import org.eclipse.swt.widgets.DirectoryDialog;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class SessionListFrame extends SingletonFrame {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private final HeadlessRiderSubapp subapp;
    private Tree tree;
    private Font treeFont;
    private Font boldFont;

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
                            subapp.getSessionIndex().getDefaultPrompts().remove(capturedDir);
                            subapp.getSessionIndex().save();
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
        });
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

        tree.removeAll();

        SessionIndex index = subapp.getSessionIndex();
        if (index == null) return;

        List<SessionIndex.SessionEntry> sessions = index.getSessions();

        // Group by working directory, preserving insertion order
        Map<String, List<SessionIndex.SessionEntry>> byDir = new LinkedHashMap<>();

        // Include all known directories (even empty ones)
        for (String dir : index.getKnownDirectories()) {
            byDir.put(dir, new ArrayList<>());
        }

        for (SessionIndex.SessionEntry entry : sessions) {
            byDir.computeIfAbsent(entry.workingDirectory, k -> new ArrayList<>()).add(entry);
        }

        for (var dirEntry : byDir.entrySet()) {
            TreeItem dirItem = new TreeItem(tree, SWT.NONE);
            dirItem.setText(dirEntry.getKey());
            dirItem.setFont(boldFont);
            dirItem.setData("dir", dirEntry.getKey());

            for (SessionIndex.SessionEntry session : dirEntry.getValue()) {
                TreeItem sessionItem = new TreeItem(dirItem, SWT.NONE);

                String dateTime = session.createdAt;
                if (dateTime.length() > 16) {
                    dateTime = dateTime.substring(0, 16);
                }

                sessionItem.setText("#" + session.sessionNumber + "  " + session.chatName + "    " + dateTime);
                sessionItem.setData("sessionId", session.sessionId);
            }

            dirItem.setExpanded(true);
        }

        updateDirectoryLabels();
    }

    private void updateDirectoryLabels() {
        if (tree == null || tree.isDisposed()) return;

        int availableWidth = tree.getClientArea().width;
        if (availableWidth <= 0) return;

        // Account for tree indent/margin (~20px for expand icon + padding)
        availableWidth -= 20;

        GC gc = new GC(tree);
        gc.setFont(boldFont);

        for (TreeItem dirItem : tree.getItems()) {
            if (dirItem.isDisposed()) continue;
            String fullPath = (String) dirItem.getData("dir");
            if (fullPath == null) continue;

            dirItem.setData("tooltip", fullPath);

            Point extent = gc.textExtent(fullPath);
            if (extent.x <= availableWidth) {
                dirItem.setText(fullPath);
            } else {
                // Truncate from the left until it fits
                String prefix = "...";
                int prefixWidth = gc.textExtent(prefix).x;
                String truncated = fullPath;
                for (int i = 1; i < fullPath.length(); i++) {
                    truncated = fullPath.substring(i);
                    if (gc.textExtent(truncated).x + prefixWidth <= availableWidth) {
                        // Try to break at a path separator
                        int sep = truncated.indexOf('\\');
                        if (sep < 0) sep = truncated.indexOf('/');
                        if (sep >= 0 && sep < truncated.length() - 1) {
                            truncated = truncated.substring(sep + 1);
                        }
                        truncated = prefix + truncated;
                        break;
                    }
                }
                dirItem.setText(truncated);
            }
        }

        gc.dispose();
    }

    @Override
    public void dispose() {
        if (treeFont != null && !treeFont.isDisposed()) treeFont.dispose();
        if (boldFont != null && !boldFont.isDisposed()) boldFont.dispose();
        super.dispose();
    }
}
