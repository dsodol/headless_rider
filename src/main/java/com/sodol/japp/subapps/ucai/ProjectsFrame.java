package com.sodol.japp.subapps.ucai;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.core.FrameStateTransition;
import com.sodol.japp.core.Global_UI_Utils;
import com.sodol.japp.core.PanelName;
import com.sodol.japp.core.SectionedBar3;
import com.sodol.japp.core.SingletonFrame;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.japp.ui.ToolbarButton;
import com.sodol.ucai.project.Project;
import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.session.Session;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.layout.RowData;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Project tree under a SectionedBar3 toolbar, laid out like ElogProjectsFrame. The toolbar holds the
 * frame-wide commands and shows the active filter; item commands are in the context menu. japp owns
 * tab visibility.
 */
public final class ProjectsFrame extends SingletonFrame implements DS_SingleRowCfg {
    @DS_ORM protected String query = "";
    @DS_ORM protected boolean showArchived;
    @DS_ORM protected boolean showArchivedSessions;
    @DS_ORM protected String selectedId = "";
    @DS_ORM protected String collapsedIds = "";
    @DS_ORM protected String topId = "";

    private final UcaiSubapp subapp;
    private ProjectCatalog catalog = ProjectCatalog.empty();
    private final Set<String> collapsed = new HashSet<>();
    private SectionedBar3 toolbar;
    /** Shown only while a filter is active: the filter text and the button that clears it. */
    private Label filterLabel;
    private ToolbarButton clearFilter;
    private Tree tree;
    private Font treeFont;
    private boolean updating;

    public ProjectsFrame(UcaiSubapp subapp) {
        super(subapp);
        this.subapp = subapp;
        loadCfg();
        restoreCollapsed();
        createContent();
    }

    @Override public String getTitle() { return "UCAI Projects"; }
    @Override public PanelName getDefaultPanel() { return PanelName.LEFT_UPPER; }

    @Override public void createContent() {
        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        layout.verticalSpacing = 0;
        setLayout(layout);
        toolbar = new SectionedBar3(this, getApp().getAppFontDataCfg().toFontData());
        toolbar.getSectionLeft().addButton("New project", "Create a top-level project", new Runnable() {
            @Override public void run() { subapp.createProject(null); }
        });
        toolbar.getSectionLeft().addButton("Refresh", "Reload projects and sessions from PostgreSQL (F5)", subapp::refresh);
        toolbar.getSectionCenter().addButton("Filter", "Filter projects and sessions (Ctrl+F)", this::showFilterDialog);
        filterLabel = toolbar.getSectionCenter().addLabel("");
        filterLabel.setLayoutData(new RowData());
        clearFilter = toolbar.getSectionCenter().addButton("Clear filter", "Show all projects (Esc)", new Runnable() {
            @Override public void run() { setFilter(""); }
        });
        clearFilter.setLayoutData(new RowData());
        toolbar.enableWrapping();
        toolbar.requestLayout();

        tree = new Tree(this, SWT.BORDER | SWT.SINGLE | SWT.V_SCROLL | SWT.H_SCROLL);
        tree.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        updateFont();
        tree.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) {
                if (!updating) {
                    UUID id = selectedNode();
                    selectedId = id == null ? "" : id.toString();
                    saveViewState();
                }
            }
        });
        tree.addListener(SWT.DefaultSelection, new Listener() {
            @Override public void handleEvent(Event event) {
                Session session = selectedSession();
                if (session != null) subapp.openSession(session.id());
                else if (event.item instanceof TreeItem) toggleExpanded((TreeItem) event.item);
            }
        });
        tree.addListener(SWT.MenuDetect, new Listener() {
            @Override public void handleEvent(Event event) {
                if (event.detail == SWT.MENU_KEYBOARD) return;
                TreeItem item = tree.getItem(tree.toControl(event.x, event.y));
                if (item == null) select(null);
                else select((UUID) item.getData());
            }
        });
        tree.addListener(SWT.Expand, new Listener() {
            @Override public void handleEvent(Event event) {
                if (updating) return;
                collapsed.remove(String.valueOf(event.item.getData()));
                saveViewState();
            }
        });
        tree.addListener(SWT.Collapse, new Listener() {
            @Override public void handleEvent(Event event) {
                if (updating) return;
                collapsed.add(String.valueOf(event.item.getData()));
                saveViewState();
            }
        });
        tree.addListener(SWT.MouseHover, new Listener() {
            @Override public void handleEvent(Event event) {
                TreeItem item = tree.getItem(new Point(event.x, event.y));
                Project project = item == null ? null : catalog.projects.get(item.getData());
                tree.setToolTipText(project == null ? null
                        : project.primaryDirectory == null ? "No primary directory" : project.primaryDirectory);
            }
        });
        tree.addListener(SWT.KeyDown, new Listener() {
            @Override public void handleEvent(Event event) {
                if (event.keyCode == SWT.F5) subapp.refresh();
                else if ((event.stateMask & SWT.MOD1) != 0 && (event.keyCode == 'f' || event.keyCode == 'F')) {
                    showFilterDialog();
                } else if (event.keyCode == SWT.ESC && !query.isEmpty()) setFilter("");
                else return;
                event.doit = false;
            }
        });
        final Menu menu = new Menu(tree);
        tree.setMenu(menu);
        menu.addListener(SWT.Show, new Listener() {
            @Override public void handleEvent(Event event) { buildContextMenu(menu); }
        });
        updateFilterState();
    }

    /** The toolbar shows the filter text and Clear filter only while a filter is active. */
    private void updateFilterState() {
        if (toolbar == null || toolbar.isDisposed()) return;
        boolean active = !query.isEmpty();
        filterLabel.setText(active ? "Filter: " + query : "");
        filterLabel.setToolTipText(active ? "Showing projects and sessions that match \"" + query + "\"" : null);
        ((RowData) filterLabel.getLayoutData()).exclude = !active;
        filterLabel.setVisible(active);
        ((RowData) clearFilter.getLayoutData()).exclude = !active;
        clearFilter.setVisible(active);
        toolbar.requestLayout();
        layout(true, true);
    }

    private void buildContextMenu(Menu menu) {
        for (MenuItem item : menu.getItems()) item.dispose();
        final Session session = selectedSession();
        if (session != null) {
            menuItem(menu, "Open Session", new Runnable() {
                @Override public void run() { subapp.openSession(session.id()); }
            });
            menuItem(menu, "Rename Session...", new Runnable() {
                @Override public void run() { subapp.renameSession(session); }
            });
            if (com.sodol.ucai.session.AgentType.of(session).isApi() && !session.effectiveArchived()) {
                menuItem(menu, "Branch Session...", new Runnable() {
                    @Override public void run() { subapp.branchSession(session, null); }
                });
            }
            menuItem(menu, session.effectiveArchived() ? "Restore Session" : "Archive Session", new Runnable() {
                @Override public void run() { subapp.archiveSession(session); }
            });
            menuItem(menu, "Delete Session...", new Runnable() {
                @Override public void run() { subapp.deleteSession(session); }
            });
            new MenuItem(menu, SWT.SEPARATOR);
        }
        final UUID id = selectedProject();
        if (id != null) {
            menuItem(menu, "New Session...", new Runnable() {
                @Override public void run() { subapp.newSession(id); }
            });
            menuItem(menu, "Import Codex Session...", new Runnable() {
                @Override public void run() { subapp.importCodexSession(id); }
            });
            projectAction(menu, session == null ? "Properties..." : "Project Properties...", id, 0);
            new MenuItem(menu, SWT.SEPARATOR);
            projectAction(menu, "Project Defaults...", id, 1);
            projectAction(menu, "Project Prompts...", id, 2);
            projectAction(menu, "Set Default MCP Directories...", id, 3);
            projectAction(menu, "Effective Defaults...", id, 4);
            new MenuItem(menu, SWT.SEPARATOR);
        }
        menuItem(menu, "New Project...", new Runnable() {
            @Override public void run() { subapp.createProject(null); }
        });
        if (id != null) {
            menuItem(menu, "New Subproject...", new Runnable() {
                @Override public void run() { subapp.createProject(id); }
            });
            menuItem(menu, catalog.isArchived(id) ? "Restore Project..." : "Archive Project...", new Runnable() {
                @Override public void run() { subapp.archiveProject(id); }
            });
            menuItem(menu, "Delete Project...", new Runnable() {
                @Override public void run() { subapp.deleteProject(id); }
            });
        }
        new MenuItem(menu, SWT.SEPARATOR);
        menuItem(menu, "Refresh\tF5", new Runnable() {
            @Override public void run() { subapp.refresh(); }
        });
        menuItem(menu, "Filter Projects...\tCtrl+F", new Runnable() {
            @Override public void run() { showFilterDialog(); }
        });
        if (!query.isEmpty()) {
            menuItem(menu, "Clear Filter", new Runnable() {
                @Override public void run() { setFilter(""); }
            });
        }
        final MenuItem archivedSessions = new MenuItem(menu, SWT.CHECK);
        archivedSessions.setText("Show Archived Sessions");
        archivedSessions.setSelection(showArchivedSessions);
        archivedSessions.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) {
                showArchivedSessions = archivedSessions.getSelection();
                rebuild(true);
                saveViewState();
            }
        });
        final MenuItem archivedItem = new MenuItem(menu, SWT.CHECK);
        archivedItem.setText("Show Archived Projects");
        archivedItem.setSelection(showArchived);
        archivedItem.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) {
                showArchived = archivedItem.getSelection();
                rebuild(true);
                saveViewState();
            }
        });
    }

    private void projectAction(Menu menu, String title, final UUID id, final int tab) {
        menuItem(menu, title, new Runnable() {
            @Override public void run() { subapp.editProject(id, tab); }
        });
    }

    private void menuItem(Menu menu, String title, final Runnable action) {
        MenuItem item = new MenuItem(menu, SWT.PUSH);
        item.setText(title);
        item.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { action.run(); }
        });
    }

    private void showFilterDialog() {
        final Shell dialog = new Shell(getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
        dialog.setText("Filter Projects");
        dialog.setLayout(new GridLayout(1, false));
        new Label(dialog, SWT.NONE).setText("Name, parent path, description or primary directory:");
        final Text filter = new Text(dialog, SWT.BORDER | SWT.SINGLE);
        GridData filterData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        filterData.widthHint = 420;
        filter.setLayoutData(filterData);
        filter.setText(query);
        filter.selectAll();
        Composite buttons = new Composite(dialog, SWT.NONE);
        buttons.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, false, false));
        buttons.setLayout(new GridLayout(2, true));
        Button ok = new Button(buttons, SWT.PUSH);
        ok.setText("OK");
        ok.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) {
                setFilter(filter.getText());
                dialog.dispose();
            }
        });
        Button cancel = new Button(buttons, SWT.PUSH);
        cancel.setText("Cancel");
        cancel.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { dialog.dispose(); }
        });
        dialog.setDefaultButton(ok);
        dialog.pack();
        var bounds = getShell().getBounds();
        var size = dialog.getSize();
        dialog.setLocation(bounds.x + (bounds.width - size.x) / 2, bounds.y + (bounds.height - size.y) / 2);
        dialog.open();
        filter.setFocus();
    }

    public void setFilter(String value) {
        query = value.trim();
        rebuild(true);
        saveViewState();
        updateFilterState();
    }

    public void showCatalog(ProjectCatalog catalog) {
        this.catalog = catalog;
        rebuild(true);
    }

    private void rebuild(boolean captureTop) {
        if (tree == null || tree.isDisposed()) return;
        if (captureTop && tree.getTopItem() != null) topId = String.valueOf(tree.getTopItem().getData());
        Set<UUID> visible = new HashSet<>();
        String needle = query.toLowerCase(Locale.ROOT).trim();
        for (Project project : catalog.projects.values()) {
            if (!showArchived && catalog.isArchived(project.id)) continue;
            String text = catalog.displayPath(project.id) + " " + project.description + " "
                    + (project.primaryDirectory == null ? "" : project.primaryDirectory);
            boolean match = text.toLowerCase(Locale.ROOT).contains(needle);
            for (Session session : subapp.sessions()) {
                if (session.projectId().equals(project.id) && (!session.effectiveArchived() || showArchivedSessions)
                        && session.label().toLowerCase(Locale.ROOT).contains(needle)) match = true;
            }
            if (!match) continue;
            for (Project ancestor : catalog.lineage(project.id)) visible.add(ancestor.id);
        }
        updating = true;
        tree.setRedraw(false);
        try {
            tree.removeAll();
            addChildren(null, null, visible);
            select(savedSelection());
            TreeItem top = find(tree.getItems(), topId);
            if (top != null) tree.setTopItem(top);
        } finally {
            tree.setRedraw(true);
            updating = false;
        }
    }

    private void addChildren(TreeItem parent, UUID parentId, Set<UUID> visible) {
        for (Project project : catalog.projects.values()) {
            if (!java.util.Objects.equals(project.parentId, parentId) || !visible.contains(project.id)) continue;
            TreeItem item = parent == null ? new TreeItem(tree, SWT.NONE) : new TreeItem(parent, SWT.NONE);
            item.setData(project.id);
            item.setText(project.name + (catalog.isArchived(project.id) ? " [archived]" : ""));
            addChildren(item, project.id, visible);
            addSessions(item, project, null);
            item.setExpanded(!collapsed.contains(project.id.toString()));
        }
    }

    /** A project's sessions as a tree: each session's branches under it. */
    private void addSessions(TreeItem parent, Project project, UUID parentSession) {
        for (Session session : subapp.sessions()) {
            if (!session.projectId().equals(project.id) || !java.util.Objects.equals(session.parentId(), parentSession)) continue;
            if (!sessionVisible(session, project)) continue;
            TreeItem chat = new TreeItem(parent, SWT.NONE);
            chat.setData(session.id());
            chat.setText(session.label() + " · " + com.sodol.ucai.session.AgentType.of(session).label
                    + (session.effectiveArchived() ? " [archived]" : ""));
            addSessions(chat, project, session.id());
            if (chat.getItemCount() > 0) chat.setExpanded(!collapsed.contains(session.id().toString()));
        }
    }

    /**
     * Shown unless archived (itself or through a parent) while archived sessions are hidden, and
     * when the filter matches it or one of its branches, which keeps the branch's parents in view.
     */
    private boolean sessionVisible(Session session, Project project) {
        if (session.effectiveArchived() && !showArchivedSessions) return false;
        String needle = query.toLowerCase(Locale.ROOT).trim();
        String haystack = catalog.displayPath(project.id) + " " + project.description + " "
                + (project.primaryDirectory == null ? "" : project.primaryDirectory) + " " + session.label();
        if (haystack.toLowerCase(Locale.ROOT).contains(needle)) return true;
        for (Session branch : subapp.sessions()) {
            if (session.id().equals(branch.parentId()) && sessionVisible(branch, project)) return true;
        }
        return false;
    }

    private TreeItem find(TreeItem[] items, String id) {
        for (TreeItem item : items) {
            if (String.valueOf(item.getData()).equals(id)) return item;
            TreeItem child = find(item.getItems(), id);
            if (child != null) return child;
        }
        return null;
    }

    private UUID selectedNode() {
        return tree.getSelectionCount() == 0 ? null : (UUID) tree.getSelection()[0].getData();
    }

    private Session selectedSession() {
        UUID selected = selectedNode();
        for (Session session : subapp.sessions()) if (session.id().equals(selected)) return session;
        return null;
    }

    public UUID selectedProject() {
        Session session = selectedSession();
        return session == null ? selectedNode() : session.projectId();
    }

    public void select(UUID id) {
        selectedId = id == null ? "" : id.toString();
        TreeItem item = find(tree.getItems(), selectedId);
        if (item == null) tree.deselectAll();
        else tree.setSelection(item);
        if (!updating) saveViewState();
    }

    public UUID savedSelection() {
        try { return selectedId.isBlank() ? null : UUID.fromString(selectedId); }
        catch (IllegalArgumentException error) { return null; }
    }

    public void setBusy(boolean busy) {
        toolbar.setEnabled(!busy);
        tree.setEnabled(!busy);
        tree.setCursor(busy ? getDisplay().getSystemCursor(SWT.CURSOR_WAIT) : null);
    }

    public void saveViewState() {
        collapsedIds = String.join(",", collapsed);
        if (tree != null && !tree.isDisposed() && tree.getTopItem() != null) {
            topId = String.valueOf(tree.getTopItem().getData());
        }
        saveCfg();
    }

    /** Double-click on a project: SWT suppresses the native toggle once DefaultSelection is hooked, so do it here. */
    private void toggleExpanded(TreeItem item) {
        if (item.getItemCount() == 0) return;
        boolean expand = !item.getExpanded();
        item.setExpanded(expand);
        // setExpanded fires no Expand/Collapse event, so record the state directly.
        String id = String.valueOf(item.getData());
        if (expand) collapsed.remove(id);
        else collapsed.add(id);
        saveViewState();
    }

    private void restoreCollapsed() {
        collapsed.clear();
        if (!collapsedIds.isEmpty()) collapsed.addAll(Arrays.asList(collapsedIds.split(",")));
    }

    @Override public ObjectNode getPersistenceSuffix() {
        saveViewState();
        return super.getPersistenceSuffix();
    }

    @Override public void loadPersistenceSuffix(ObjectNode suffix) {
        super.loadPersistenceSuffix(suffix);
        restoreCollapsed();
        rebuild(false);
        updateFilterState();
    }

    @Override public void onFrameStateChanged(FrameStateTransition transition) {
        if (transition.becameVisible()) subapp.ensureLoaded(null);
        if (transition.becameHidden()) saveViewState();
    }

    @Override public void prepareForExit(Consumer<Boolean> callback) {
        callback.accept(subapp.canCloseProjectManagement());
    }

    private void updateFont() {
        Font previous = treeFont;
        treeFont = Global_UI_Utils.createFont(getApp().getAppFontDataCfg().toFontData());
        tree.setFont(treeFont);
        if (previous != null && !previous.isDisposed()) previous.dispose();
    }

    @Override public void onAppConfigChanged() {
        if (toolbar != null && !toolbar.isDisposed()) toolbar.updateFont(getApp().getAppFontDataCfg().toFontData());
        if (tree != null && !tree.isDisposed()) updateFont();
        layout(true, true);
    }

    @Override public void dispose() {
        if (treeFont != null && !treeFont.isDisposed()) treeFont.dispose();
        if (toolbar != null && !toolbar.getBarFont().isDisposed()) toolbar.getBarFont().dispose();
        super.dispose();
    }
}
