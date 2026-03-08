package com.sodol.japp.subapps.headless_rider;

import com.sodol.japp.core.PanelName;
import com.sodol.japp.core.SingletonFrame;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class SessionListFrame extends SingletonFrame {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private final HeadlessRiderSubapp subapp;
    private Tree tree;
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

        // Bold font for directory nodes
        FontData[] fd = tree.getFont().getFontData();
        for (FontData f : fd) {
            f.setStyle(f.getStyle() | SWT.BOLD);
        }
        boldFont = new Font(tree.getDisplay(), fd);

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
        });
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
    }

    @Override
    public void dispose() {
        if (boldFont != null && !boldFont.isDisposed()) {
            boldFont.dispose();
        }
        super.dispose();
    }
}
