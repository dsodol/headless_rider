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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public class HeadlessRiderSubapp extends Subapp {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private final Map<String, HeadlessRiderFrame> openFrames = new HashMap<>();
    private int nextDisplayNumber = 1;

    private ToolbarButton toolbarButton;
    private MenuItem menuItem;

    public HeadlessRiderSubapp(App app) {
        super(app);
    }

    @Override
    public void initSubapp() {
        createToolbarButton();
        createMenuItem();
        log.debug("HeadlessRiderSubapp initialized");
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

        log.info("Created '{}' (uuid={}, wd={})", dialog.getName(), uuid, dialog.getWorkingDirectory());
        return frame;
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
