package com.sodol.japp.subapps.elog_editor;

import com.sodol.japp.core.ContentFrame;
import com.sodol.japp.core.DSCTabFolderRenderer;
import com.sodol.japp.core.PanelName;
import com.sodol.japp.core.SectionedBar3;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.headless_rider.elog.CheckReport;
import com.sodol.headless_rider.elog.Project;
import com.sodol.japp.ui.ToolbarButton;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.CTabFolder;
import org.eclipse.swt.custom.CTabItem;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * One project's frame: a Properties tab with the shared project form and a Check tab that runs
 * the project verification and shows the report in WebView2. Multi-instance, one per project id;
 * opened from the project tree and restored by id when pinned. Tabs are a CTabFolder configured
 * like the japp panels (default square style, DSCTabFolderRenderer); each tab has a SectionedBar3
 * toolbar like the other japp frames.
 */
public final class ElogProjectFrame extends ContentFrame implements DS_SingleRowCfg {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    @DS_ORM protected String projectId;
    @DS_ORM protected int selectedTab;
    /** Whether the check also verifies the syslib files, not only the project's own. */
    @DS_ORM protected boolean includeSyslib = true;

    private CTabFolder tabs;
    private SectionedBar3 propertiesBar;
    private SectionedBar3 checkBar;
    private ElogProjectForm form;
    private ToolbarButton apply;
    private ToolbarButton revert;
    private ToolbarButton checkButton;
    private Button includeSyslibButton;
    private Label checkStatus;
    private ElogCheckReportView report;
    private boolean checkRunning;

    public ElogProjectFrame(ElogEditorSubapp owner, String projectId) {
        super(owner);
        this.projectId = projectId;
    }

    @Override
    public ElogEditorSubapp getOwnerSubapp() { return (ElogEditorSubapp) super.getOwnerSubapp(); }

    Project project() { return getOwnerSubapp().project(projectId); }

    @Override
    public String getTitle() {
        Project project = project();
        return project == null ? "Elog project" : project.name();
    }

    @Override
    public PanelName getDefaultPanel() { return PanelName.CENTER_LEFT; }

    @Override
    public void createContent() {
        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        setLayout(layout);
        // Same construction as DSPanel, minus the close boxes: default square CTabFolder look and the japp renderer.
        tabs = new CTabFolder(this, SWT.NONE);
        tabs.setRenderer(new DSCTabFolderRenderer(tabs));
        tabs.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        createPropertiesTab();
        createCheckTab();
        tabs.setFont(propertiesBar.getBarFont());
        tabs.setSelection(Math.max(0, Math.min(selectedTab, tabs.getItemCount() - 1)));
        tabs.addListener(SWT.Selection, e -> selectedTab = tabs.getSelectionIndex());
        addListener(SWT.Dispose, e -> {
            propertiesBar.getBarFont().dispose();
            checkBar.getBarFont().dispose();
            log.debug("Elog project frame disposed for {}", getTitle());
        });
    }

    @Override
    public void onAppConfigChanged() {
        if (propertiesBar == null || propertiesBar.isDisposed()) return;
        propertiesBar.updateFont(getApp().getAppFontDataCfg().toFontData());
        checkBar.updateFont(getApp().getAppFontDataCfg().toFontData());
        includeSyslibButton.setFont(checkBar.getBarFont());
        tabs.setFont(propertiesBar.getBarFont());
        layout(true, true);
    }

    private SectionedBar3 bar(Composite parent) {
        SectionedBar3 bar = new SectionedBar3(parent, getApp().getAppFontDataCfg().toFontData());
        bar.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        return bar;
    }

    private static Composite tabPage(CTabFolder folder, String title) {
        CTabItem item = new CTabItem(folder, SWT.NONE);
        item.setText(title);
        Composite page = new Composite(folder, SWT.NONE);
        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        layout.verticalSpacing = 0;
        page.setLayout(layout);
        item.setControl(page);
        return page;
    }

    /** 0 = Properties, 1 = Check. */
    void selectTab(int index) {
        if (tabs == null || tabs.isDisposed()) {
            selectedTab = index;
            return;
        }
        int clamped = Math.max(0, Math.min(index, tabs.getItemCount() - 1));
        tabs.setSelection(clamped);
        selectedTab = clamped;
    }

    // =========================================================================
    // Properties
    // =========================================================================

    private void createPropertiesTab() {
        Composite page = tabPage(tabs, "Properties");
        propertiesBar = bar(page);
        apply = propertiesBar.getSectionLeft().addButton("Apply", "Save the registration and reindex", this::applyProperties);
        revert = propertiesBar.getSectionLeft().addButton("Revert", "Discard unsaved edits", () -> form.reset());
        propertiesBar.enableWrapping();
        propertiesBar.requestLayout();

        Composite body = new Composite(page, SWT.NONE);
        GridLayout bodyLayout = new GridLayout(1, false);
        bodyLayout.marginWidth = 10;
        bodyLayout.marginHeight = 10;
        body.setLayout(bodyLayout);
        body.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        form = new ElogProjectForm(body, getOwnerSubapp(), project());
        form.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        form.setOnChanged(this::updatePropertyButtons);
        updatePropertyButtons();
    }

    private void updatePropertyButtons() {
        if (apply == null || apply.isDisposed()) return;
        boolean modified = form.isModified();
        apply.setEnabled(form.isValid() && modified);
        revert.setEnabled(modified);
    }

    private void applyProperties() {
        if (!form.isValid()) return;
        Project edited = form.build();
        if (edited.equals(project())) return;
        if (getOwnerSubapp().saveProject(edited)) log.debug("Elog project properties applied for {}", edited.name());
    }

    /** The registrations changed: refresh the form and the title, or close when the project is gone. */
    void projectsChanged() {
        if (isDisposed()) return;
        Project project = project();
        if (project == null) {
            close();
            return;
        }
        form.setProject(project);  // The stored registration wins over unsaved form edits.
        updateTabText();
        updatePropertyButtons();
    }

    @Override
    public void handleCloseRequest() { close(); }

    // =========================================================================
    // Check
    // =========================================================================

    private void createCheckTab() {
        Composite page = tabPage(tabs, "Check");
        checkBar = bar(page);
        checkButton = checkBar.getSectionLeft().addButton("Check",
                "Verify syntax, keywords and name resolution in every project file", this::runCheck);
        includeSyslibButton = new Button(checkBar.getSectionLeft().getComposite(), SWT.CHECK);
        includeSyslibButton.setText("Include syslib");
        includeSyslibButton.setToolTipText("Also verify the syslib files; the syslib is always used for name resolution");
        includeSyslibButton.setFont(checkBar.getBarFont());
        includeSyslibButton.setSelection(includeSyslib);
        includeSyslibButton.addListener(SWT.Selection, e -> includeSyslib = includeSyslibButton.getSelection());
        checkStatus = checkBar.getSectionRight().addLabel("");
        checkBar.enableWrapping();
        checkBar.requestLayout();

        report = new ElogCheckReportView(page, getApp(), "Press Check to verify the project.", this::openLocation);
        report.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
    }

    private void openLocation(Path file, int line, int column) {
        if (file == null) return;
        getOwnerSubapp().openAt(file, line, column, projectId);
    }

    private void runCheck() {
        Project project = project();
        if (project == null || checkRunning) return;
        checkRunning = true;
        checkButton.setEnabled(false);
        checkStatus.setText("Checking " + project.name() + "…");
        checkBar.requestLayout();
        getOwnerSubapp().checkProject(project, includeSyslib, this::showReport, this::showCheckError);
    }

    private void showReport(CheckReport result) {
        if (isDisposed()) return;
        checkRunning = false;
        checkButton.setEnabled(true);
        checkStatus.setText(LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "  " + result.files()
                + " files, " + result.errors() + " errors, " + result.warnings() + " warnings  (" + result.millis()
                + " ms, " + result.engine() + ")");
        checkBar.requestLayout();
        report.show(result);
    }

    private void showCheckError(String error) {
        if (isDisposed()) return;
        checkRunning = false;
        checkButton.setEnabled(true);
        checkStatus.setText(error);
        checkBar.requestLayout();
        report.showError(error);
    }
}
