package com.sodol.japp.subapps.headless_rider;

import com.sodol.japp.core.PanelName;
import com.sodol.japp.core.SingletonFrame;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class SessionListFrame extends SingletonFrame {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private final HeadlessRiderSubapp subapp;
    private Tree tree;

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

        tree.addListener(SWT.MouseDoubleClick, e -> {
            TreeItem[] selection = tree.getSelection();
            if (selection.length == 0) return;

            TreeItem item = selection[0];
            String sessionId = (String) item.getData();
            if (sessionId == null) return; // directory node, ignore

            subapp.openSession(sessionId);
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
        for (SessionIndex.SessionEntry entry : sessions) {
            byDir.computeIfAbsent(entry.workingDirectory, k -> new java.util.ArrayList<>()).add(entry);
        }

        for (var dirEntry : byDir.entrySet()) {
            TreeItem dirItem = new TreeItem(tree, SWT.NONE);
            dirItem.setText(dirEntry.getKey());

            for (SessionIndex.SessionEntry session : dirEntry.getValue()) {
                TreeItem sessionItem = new TreeItem(dirItem, SWT.NONE);

                String dateTime = session.createdAt;
                if (dateTime.length() > 16) {
                    dateTime = dateTime.substring(0, 16); // trim to "2026-03-08 10:10"
                }

                sessionItem.setText("#" + session.sessionNumber + "  " + session.chatName + "    " + dateTime);
                sessionItem.setData(session.sessionId);
            }

            dirItem.setExpanded(true);
        }
    }
}
