package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.core.*;
import com.sodol.japp.ui.ToolbarButton;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.swt.widgets.Menu;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public class HeadlessRiderSubapp extends Subapp {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private final Map<String, HeadlessRiderFrame> openFrames = new HashMap<>();
    private int nextDisplayNumber = 1;

    private static final String CHATS_DIR = "data_runtime/headless_rider_chats";

    private ToolbarButton toolbarButton;
    private MenuItem menuItem;
    private SessionIndex sessionIndex;
    private SessionListFrame sessionListFrame;

    public HeadlessRiderSubapp(App app) {
        super(app);
        sessionListFrame = new SessionListFrame(this);
    }

    @Override
    public void initSubapp() {
        Path chatsDir = app.getWorkingDirectory().resolve(CHATS_DIR);
        sessionIndex = new SessionIndex(chatsDir);
        sessionIndex.load();
        sessionListFrame.refresh();

        createToolbarButton();
        createMenuItem();
        log.debug("HeadlessRiderSubapp initialized");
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
    }

    public HeadlessRiderFrame createNew() {
        NewChatDialog dialog = new NewChatDialog(app.getShell(), app.getWorkingDirectory());
        if (!dialog.open()) {
            return null;
        }

        String uuid = UUID.randomUUID().toString();
        int displayNum = nextDisplayNumber++;

        HeadlessRiderFrame frame = new HeadlessRiderFrame(this);
        frame.setFrameUuid(uuid);
        frame.setDisplayNumber(displayNum);
        frame.setChatName(dialog.getName());
        frame.setWorkingDirectory(dialog.getWorkingDirectory().toString());
        frame.createContent();

        openFrames.put(uuid, frame);
        app.route(frame, PanelName.CENTER_LEFT);

        // Register in session index
        if (sessionIndex != null) {
            sessionIndex.addSession(uuid, dialog.getName(),
                    dialog.getWorkingDirectory().toString(),
                    java.time.LocalDateTime.now().format(Globals.TIMESTAMP_FORMAT),
                    frame.getSessionFileName());
            sessionListFrame.refresh();
        }

        log.info("Created '{}' (uuid={}, wd={})", dialog.getName(), uuid, dialog.getWorkingDirectory());
        return frame;
    }

    public void openSession(String sessionId) {
        // Already open — activate
        HeadlessRiderFrame existing = openFrames.get(sessionId);
        if (existing != null) {
            app.activate(existing);
            return;
        }

        // Look up in index
        SessionIndex.SessionEntry entry = sessionIndex.findBySessionId(sessionId);
        if (entry == null) {
            log.warn("Session not found in index: {}", sessionId);
            return;
        }

        int displayNum = nextDisplayNumber++;

        HeadlessRiderFrame frame = new HeadlessRiderFrame(this);
        frame.setFrameUuid(entry.sessionId);
        frame.setDisplayNumber(displayNum);
        frame.setChatName(entry.chatName);
        frame.setWorkingDirectory(entry.workingDirectory);
        frame.createContent();

        openFrames.put(entry.sessionId, frame);
        app.route(frame, PanelName.CENTER_LEFT);

        log.info("Opened session '{}' (uuid={})", entry.chatName, entry.sessionId);
    }

    @Override
    public ContentFrame getOrCreateFrame(String frameClassName, ObjectNode suffix) {
        if (!frameClassName.equals(HeadlessRiderFrame.class.getName())) {
            return null;
        }

        String uuid = suffix.has("frameUuid") ? suffix.get("frameUuid").asText() : null;
        if (uuid == null) {
            uuid = UUID.randomUUID().toString();
        }

        HeadlessRiderFrame existing = openFrames.get(uuid);
        if (existing != null) {
            return existing;
        }

        int displayNum = nextDisplayNumber++;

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

        if (toolbarButton != null && !toolbarButton.isDisposed()) {
            toolbarButton.dispose();
            toolbarButton = null;
            app.getToolbar().layout(true);
        }

        if (menuItem != null && !menuItem.isDisposed()) {
            menuItem.dispose();
            menuItem = null;
        }

        log.info("HeadlessRiderSubapp stopped");
    }
}
