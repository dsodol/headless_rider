package com.sodol.japp.subapps.elog_ide_client;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.core.App;
import com.sodol.japp.core.ContentFrame;
import com.sodol.japp.core.Subapp;
import com.sodol.japp.core.cfg.DS_Label;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.japp.ui.ToolbarButton;
import com.sodol.japp.ui.options.CfgUI;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.MenuItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.util.ArrayList;

/**
 * Shows the ElogIdeWeb browser editor inside this application: each {@link ElogIdeFrame} is one
 * WebView2 pointed at the page served by the ElogIdeWeb process (elog_ide project, port 9610 by
 * default). The engine, the buffers and the project registry live in that process; this subapp
 * only knows the server URL and which project each tab shows.
 */
public class ElogIdeClientSubapp extends Subapp implements DS_SingleRowCfg {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    public static final String DEFAULT_SERVER_URL = "http://127.0.0.1:9610";

    /** Where ElogIdeWeb listens; Options -> ElogIdeWeb -> Api port on that side. */
    @DS_ORM @DS_Label("ElogIdeWeb server URL") protected String serverUrl = DEFAULT_SERVER_URL;

    private MenuItem menuItem;
    private ToolbarButton toolbarButton;

    public ElogIdeClientSubapp(App app) {
        super(app);
    }

    @Override
    public void initSubapp() {
        loadCfg();
        Menu newMenu = app.getMenu().getNewMenu();
        menuItem = new MenuItem(newMenu, SWT.PUSH);
        menuItem.setText("Elog IDE");
        menuItem.addListener(SWT.Selection, e -> openFrame(""));
        toolbarButton = app.getToolbar().getSubappsSection().addButton("EW", "Elog IDE: open the project picker",
                () -> openFrame(""));
        log.info("ElogIdeClient initialized (server {})", serverUrl());
    }

    /** The server URL without a trailing slash, so routes can be appended. */
    String serverUrl() {
        String url = serverUrl == null ? "" : serverUrl.strip();
        if (url.isEmpty()) url = DEFAULT_SERVER_URL;
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        return url;
    }

    /** Open a new tab; an empty project id shows the picker page. Every call creates another tab. */
    public ElogIdeFrame openFrame(String projectId) {
        ElogIdeFrame frame = new ElogIdeFrame(this, projectId, "");
        frame.createContent();
        app.route(frame, frame.getDefaultPanel());
        app.showAndActivateFrame(frame);
        log.info("Opened Elog IDE tab (project '{}')", projectId);
        return frame;
    }

    @Override
    public ContentFrame getOrCreateFrame(String frameClassName, ObjectNode suffix) {
        if (!frameClassName.equals(ElogIdeFrame.class.getName())) {
            return super.getOrCreateFrame(frameClassName, suffix);
        }
        // The suffix holds the frame's @DS_ORM fields; passing them through the constructor keeps
        // one initialisation path for new and restored tabs.
        ElogIdeFrame frame = new ElogIdeFrame(this,
                suffix == null ? "" : suffix.path("projectId").asText(""),
                suffix == null ? "" : suffix.path("projectName").asText(""));
        frame.createContent();
        log.info("Restored Elog IDE tab (project '{}')", frame.projectId());
        return frame;
    }

    @Override
    public void onFrameClosed(ContentFrame frame) {
        frames.remove(frame);
    }

    @Override
    public String getOptionsDlgTabName() { return "Elog IDE"; }

    @Override
    public String getMenuLabel() { return "Elog IDE"; }

    @Override
    public boolean canCreateNew() { return true; }

    @Override
    public void onOptionsDlgApply(CfgUI cfgUI) {
        String previous = serverUrl();
        super.onOptionsDlgApply(cfgUI);
        saveCfg();
        if (!previous.equals(serverUrl())) {
            log.info("ElogIdeWeb server URL changed to {}", serverUrl());
            for (ContentFrame frame : new ArrayList<>(frames)) {
                if (frame instanceof ElogIdeFrame elog && !elog.isDisposed()) elog.serverChanged();
            }
        }
    }

    @Override
    public void saveSubapp() {
        saveCfg();
    }

    @Override
    public void stopSubapp() {
        for (ContentFrame frame : new ArrayList<>(frames)) frame.close();
        if (menuItem != null && !menuItem.isDisposed()) menuItem.dispose();
        menuItem = null;
        if (toolbarButton != null && !toolbarButton.isDisposed()) {
            toolbarButton.dispose();
            app.getToolbar().layout(true);
        }
        toolbarButton = null;
        saveCfg();
        log.info("ElogIdeClient stopped");
    }
}
