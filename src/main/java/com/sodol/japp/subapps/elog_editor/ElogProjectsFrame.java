package com.sodol.japp.subapps.elog_editor;

import com.sodol.japp.core.IconCache;
import com.sodol.japp.core.PanelName;
import com.sodol.japp.core.SectionedBar3;
import com.sodol.japp.core.SingletonFrame;
import com.sodol.headless_rider.elog.Project;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Project explorer: one tree, projects at the top level, below each its source directories and
 * syslib, expanding lazily down to .elog files. Projects are edited in ElogProjectDialog; the
 * context menu offers it plus quick actions. Singleton, created with the subapp so it is listed
 * in "Show Hidden".
 */
public final class ElogProjectsFrame extends SingletonFrame {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private enum Kind { SOURCE, SYSLIB }

    private record ProjectNode(Project project) {}
    /** {@code top} marks a configured directory (removable) rather than a subdirectory found on disk. */
    private record DirNode(Project project, Kind kind, Path directory, boolean top) {}
    private record FileNode(Project project, Path file) {}
    private static final Object PLACEHOLDER = new Object();

    private SectionedBar3 toolbar;
    private Tree tree;
    private Label statusLine;
    private List<Project> shownProjects = List.of();
    private final Set<String> expandedKeys = new HashSet<>();

    public ElogProjectsFrame(ElogEditorSubapp owner) {
        super(owner);
        createContent();
    }

    @Override
    public ElogEditorSubapp getOwnerSubapp() { return (ElogEditorSubapp) super.getOwnerSubapp(); }

    @Override
    public String getTitle() { return "Elog projects"; }

    @Override
    public PanelName getDefaultPanel() { return PanelName.LEFT_LOWER; }

    @Override
    public void createContent() {
        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        layout.verticalSpacing = 0;
        setLayout(layout);

        toolbar = new SectionedBar3(this, getApp().getAppFontDataCfg().toFontData());
        toolbar.getSectionLeft().addButton("New project", "Register a project", this::newProject);
        toolbar.getSectionLeft().addButton("Reindex", "Re-read all project and syslib files", getOwnerSubapp()::reindexProjects);
        toolbar.getSectionRight().addButton("Collapse", "Collapse the tree", this::collapseAll);
        toolbar.enableWrapping();
        toolbar.requestLayout();

        tree = new Tree(this, SWT.SINGLE | SWT.BORDER | SWT.V_SCROLL | SWT.H_SCROLL);
        tree.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        tree.setFont(toolbar.getBarFont());
        tree.addListener(SWT.Expand, e -> expanded((TreeItem) e.item));
        tree.addListener(SWT.Collapse, e -> expandedKeys.remove(key((TreeItem) e.item)));
        tree.addListener(SWT.DefaultSelection, e -> activate((TreeItem) e.item));
        tree.addListener(SWT.MenuDetect, this::showMenu);
        tree.addListener(SWT.MouseHover, e -> {
            TreeItem item = tree.getItem(new Point(e.x, e.y));
            Object tip = item == null ? null : item.getData("tooltip");
            String text = tip instanceof String string && !string.isEmpty() ? string : null;
            if (!Objects.equals(text, tree.getToolTipText())) tree.setToolTipText(text);
        });
        tree.addListener(SWT.Selection, e -> updateStatusLine());

        statusLine = new Label(this, SWT.NONE);
        GridData statusData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        statusData.horizontalIndent = 4;
        statusLine.setLayoutData(statusData);
        statusLine.setFont(toolbar.getBarFont());
        addListener(SWT.Dispose, e -> toolbar.getBarFont().dispose());
        refresh();
    }

    // =========================================================================
    // Building the tree
    // =========================================================================

    /** Rebuild the whole tree from the subapp's projects, keeping expansion and selection. */
    void refresh() {
        if (tree == null || tree.isDisposed()) return;
        Object selected = tree.getSelectionCount() == 0 ? null : tree.getSelection()[0].getData();
        String selectedKey = tree.getSelectionCount() == 0 ? null : key(tree.getSelection()[0]);
        tree.setRedraw(false);
        try {
            tree.removeAll();
            shownProjects = List.copyOf(getOwnerSubapp().projects());
            String error = getOwnerSubapp().projectConfigurationError();
            if (!error.isEmpty()) {
                TreeItem item = new TreeItem(tree, SWT.NONE);
                item.setText(error);
                item.setImage(icon(IconCache.ALERT_RED));
            }
            for (Project project : shownProjects) createProjectItem(project);
            if (shownProjects.isEmpty() && error.isEmpty()) {
                TreeItem hint = new TreeItem(tree, SWT.NONE);
                hint.setText("No projects. Right-click or use New project.");
                hint.setForeground(getDisplay().getSystemColor(SWT.COLOR_DARK_GRAY));
            }
            if (selectedKey != null) selectByKey(tree.getItems(), selectedKey);
        } finally {
            tree.setRedraw(true);
        }
        updateStatusLine();
        log.trace("Elog project tree rebuilt: {} projects, selection {}", shownProjects.size(), selected);
    }

    /**
     * Reflect the index state: error icons, tooltips and the status line. Widgets are touched only
     * when their content changed, so the routine index pass never repaints the tree. Rebuilds when
     * the project list itself changed.
     */
    void refreshStatus() {
        if (tree == null || tree.isDisposed()) return;
        if (!shownProjects.equals(getOwnerSubapp().projects())) {
            refresh();
            return;
        }
        for (TreeItem item : tree.getItems()) {
            if (item.getData() instanceof ProjectNode node) describeProject(item, node.project());
        }
        updateStatusLine();
    }

    /** Status of the selected node's project in the line under the tree. */
    private void updateStatusLine() {
        if (statusLine == null || statusLine.isDisposed()) return;
        Project project = null;
        if (tree.getSelectionCount() > 0) project = projectOf(tree.getSelection()[0].getData());
        if (project == null && !shownProjects.isEmpty()) project = shownProjects.get(0);
        String text = project == null ? "" : project.name() + ": " + getOwnerSubapp().projectStatus(project);
        if (!text.equals(statusLine.getText())) statusLine.setText(text);
    }

    private static Project projectOf(Object data) {
        if (data instanceof ProjectNode node) return node.project();
        if (data instanceof DirNode node) return node.project();
        if (data instanceof FileNode node) return node.project();
        return null;
    }

    private void createProjectItem(Project project) {
        TreeItem item = new TreeItem(tree, SWT.NONE);
        item.setData(new ProjectNode(project));
        item.setText(project.name());
        describeProject(item, project);
        for (Path root : project.roots()) createDirItem(item, new DirNode(project, Kind.SOURCE, root, true), root.toString());

        Path syslib = project.syslib() != null ? project.syslib() : getOwnerSubapp().defaultSyslibDir();
        if (syslib == null) {
            TreeItem none = new TreeItem(item, SWT.NONE);
            none.setData(new DirNode(project, Kind.SYSLIB, null, true));
            none.setImage(icon(IconCache.FOLDER));
            none.setText("Syslib: (none)");
        } else {
            String label = "Syslib: " + syslib + (project.syslib() == null ? "  (default)" : "");
            createDirItem(item, new DirNode(project, Kind.SYSLIB, syslib, true), label);
        }
        restoreExpansion(item);
    }

    /** Icon and tooltip of a project row; the label is the name alone and never changes with the index. */
    private void describeProject(TreeItem item, Project project) {
        String errors = getOwnerSubapp().projectErrors(project);
        org.eclipse.swt.graphics.Image image = icon(errors.isEmpty() ? IconCache.FOLDER_OPEN : IconCache.ALERT_RED);
        if (item.getImage() != image) item.setImage(image);
        StringBuilder tip = new StringBuilder(getOwnerSubapp().projectStatus(project)).append('\n');
        for (Path root : project.roots()) tip.append('\n').append(root);
        if (!errors.isEmpty()) tip.append('\n').append('\n').append(errors);
        item.setData("tooltip", tip.toString().strip());
    }

    private TreeItem createDirItem(TreeItem parent, DirNode node, String label) {
        TreeItem item = new TreeItem(parent, SWT.NONE);
        item.setData(node);
        item.setText(label);
        item.setImage(icon(IconCache.FOLDER));
        if (node.directory() != null && Files.isDirectory(node.directory())) {
            TreeItem placeholder = new TreeItem(item, SWT.NONE);
            placeholder.setData(PLACEHOLDER);
        } else if (node.directory() != null) {
            item.setForeground(getDisplay().getSystemColor(SWT.COLOR_RED));
            item.setText(label + "  (unavailable)");
        }
        restoreExpansion(item);
        return item;
    }

    private void restoreExpansion(TreeItem item) {
        if (!expandedKeys.contains(key(item))) return;
        populate(item);
        item.setExpanded(true);
    }

    private void expanded(TreeItem item) {
        expandedKeys.add(key(item));
        populate(item);
    }

    /** Replace the placeholder child with the directory's subdirectories and .elog files. */
    private void populate(TreeItem item) {
        if (!(item.getData() instanceof DirNode node) || node.directory() == null) return;
        if (item.getItemCount() != 1 || item.getItem(0).getData() != PLACEHOLDER) return;
        item.getItem(0).dispose();
        List<Path> directories = new ArrayList<>();
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(node.directory())) {
            for (Path entry : entries) {
                if (Files.isDirectory(entry)) {
                    if (!entry.getFileName().toString().equals(".git")) directories.add(entry);
                } else if (ElogEditorSubapp.isElogFile(entry)) files.add(entry);
            }
        } catch (IOException ex) {
            TreeItem failed = new TreeItem(item, SWT.NONE);
            failed.setText("(unavailable: " + ex.getMessage() + ")");
            failed.setForeground(getDisplay().getSystemColor(SWT.COLOR_RED));
            return;
        }
        Comparator<Path> byName = Comparator.comparing(path -> path.getFileName().toString().toLowerCase(Locale.ROOT));
        directories.sort(byName);
        files.sort(byName);
        for (Path directory : directories) {
            createDirItem(item, new DirNode(node.project(), node.kind(), directory, false), directory.getFileName().toString());
        }
        for (Path file : files) {
            TreeItem child = new TreeItem(item, SWT.NONE);
            child.setData(new FileNode(node.project(), file));
            child.setText(file.getFileName().toString());
            child.setImage(icon(IconCache.MD_EDITOR));
        }
        if (directories.isEmpty() && files.isEmpty()) {
            TreeItem empty = new TreeItem(item, SWT.NONE);
            empty.setText("(empty)");
            empty.setForeground(getDisplay().getSystemColor(SWT.COLOR_DARK_GRAY));
        }
    }

    /** Stable identity of a node across rebuilds, for expansion and selection. */
    private static String key(TreeItem item) {
        Object data = item.getData();
        if (data instanceof ProjectNode node) return "project|" + node.project().id();
        if (data instanceof DirNode node) return "dir|" + node.project().id() + "|" + node.kind() + "|" + node.directory();
        if (data instanceof FileNode node) return "file|" + node.project().id() + "|" + node.file();
        return "text|" + item.getText();
    }

    private boolean selectByKey(TreeItem[] items, String wanted) {
        for (TreeItem item : items) {
            if (key(item).equals(wanted)) {
                tree.setSelection(item);
                return true;
            }
            if (selectByKey(item.getItems(), wanted)) return true;
        }
        return false;
    }

    private org.eclipse.swt.graphics.Image icon(IconCache.IconDef def) {
        return getApp().getIconCache().get(def);
    }

    private void collapseAll() {
        expandedKeys.clear();
        for (TreeItem item : tree.getItems()) item.setExpanded(false);
    }

    // =========================================================================
    // Interaction
    // =========================================================================

    /** Enter or double-click: files open in the editor, projects open their frame; folders are left to the tree. */
    private void activate(TreeItem item) {
        if (item == null) return;
        if (item.getData() instanceof FileNode node) {
            getOwnerSubapp().openFile(node.file(), node.project().id());
        } else if (item.getData() instanceof ProjectNode node) {
            getOwnerSubapp().openProject(node.project(), 0);
        }
    }

    private void showMenu(Event event) {
        Point point = tree.toControl(event.x, event.y);
        TreeItem item = tree.getItem(point);
        if (item != null) tree.setSelection(item);
        Object data = item == null ? null : item.getData();
        Menu menu = new Menu(tree);

        if (data instanceof ProjectNode node) {
            Project project = node.project();
            menuItem(menu, "Open", () -> getOwnerSubapp().openProject(project, 0));
            menuItem(menu, "Properties", () -> getOwnerSubapp().openProject(project, 0));
            menuItem(menu, "Check", () -> getOwnerSubapp().openProject(project, 1));
            new MenuItem(menu, SWT.SEPARATOR);
            menuItem(menu, "Add source directory...", () -> addDirectory(project, Kind.SOURCE));
            new MenuItem(menu, SWT.SEPARATOR);
            menuItem(menu, "Reindex", getOwnerSubapp()::reindexProjects);
            new MenuItem(menu, SWT.SEPARATOR);
            menuItem(menu, "Remove project", () -> remove(project));
        } else if (data instanceof DirNode node && node.top()) {
            Project project = node.project();
            switch (node.kind()) {
                case SOURCE -> menuItem(menu, "Remove source directory", () -> removeSource(project, node.directory()))
                        .setEnabled(project.roots().size() > 1);
                case SYSLIB -> menuItem(menu, "Properties", () -> getOwnerSubapp().openProject(project, 0));
            }
            if (node.directory() != null) menuItem(menu, "Refresh", () -> reload(item));
        } else if (data instanceof DirNode) {
            menuItem(menu, "Refresh", () -> reload(item));
        } else if (data instanceof FileNode node) {
            menuItem(menu, "Open", () -> getOwnerSubapp().openFile(node.file(), node.project().id()));
        }
        if (menu.getItemCount() > 0) new MenuItem(menu, SWT.SEPARATOR);
        menuItem(menu, "New project...", this::newProject);
        menuItem(menu, "Reindex all", getOwnerSubapp()::reindexProjects);
        menu.addListener(SWT.Hide, e -> getDisplay().asyncExec(menu::dispose));
        menu.setLocation(event.x, event.y);
        menu.setVisible(true);
    }

    private MenuItem menuItem(Menu menu, String label, Runnable action) {
        MenuItem item = new MenuItem(menu, SWT.PUSH);
        item.setText(label);
        item.addListener(SWT.Selection, e -> action.run());
        return item;
    }

    private void reload(TreeItem item) {
        for (TreeItem child : item.getItems()) child.dispose();
        TreeItem placeholder = new TreeItem(item, SWT.NONE);
        placeholder.setData(PLACEHOLDER);
        populate(item);
        item.setExpanded(true);
        expandedKeys.add(key(item));
    }

    // =========================================================================
    // Editing projects
    // =========================================================================

    private void newProject() {
        Project project = ElogProjectDialog.open(getShell(), getOwnerSubapp());
        if (project == null) return;
        String key = "project|" + project.id();
        expandedKeys.add(key);
        if (!save(project)) expandedKeys.remove(key);
    }

    /** Quick single-directory addition from the context menu; the full form is in the project frame. */
    private void addDirectory(Project project, Kind kind) {
        String title = switch (kind) {
            case SOURCE -> "Add source directory to " + project.name();
            case SYSLIB -> "Syslib directory for " + project.name();
        };
        Path start = switch (kind) {
            case SOURCE -> project.roots().get(0);
            case SYSLIB -> project.syslib() != null ? project.syslib() : getOwnerSubapp().defaultSyslibDir();
        };
        Path directory = ElogProjectForm.chooseDirectory(getShell(), getOwnerSubapp(), title, start);
        if (directory == null) return;
        switch (kind) {
            case SOURCE -> {
                if (project.roots().contains(directory)) return;
                List<Path> roots = new ArrayList<>(project.roots());
                roots.add(directory);
                save(new Project(project.id(), project.name(), roots, project.syslib(), project.engine()));
            }
            case SYSLIB -> save(project.withSyslib(directory));
        }
    }

    private void removeSource(Project project, Path root) {
        List<Path> roots = new ArrayList<>(project.roots());
        roots.remove(root);
        if (roots.isEmpty()) return;
        save(new Project(project.id(), project.name(), roots, project.syslib(), project.engine()));
    }

    private void remove(Project project) {
        MessageBox confirm = new MessageBox(getShell(), SWT.ICON_QUESTION | SWT.YES | SWT.NO);
        confirm.setText("Remove Elog project");
        confirm.setMessage("Remove the registration of \"" + project.name() + "\"?\n\nFiles on disk are not touched.");
        if (confirm.open() != SWT.YES) return;
        List<Project> replacement = new ArrayList<>();
        for (Project existing : getOwnerSubapp().projects()) if (!existing.id().equals(project.id())) replacement.add(existing);
        try {
            getOwnerSubapp().saveProjects(replacement);
        } catch (IOException | RuntimeException ex) {
            getOwnerSubapp().showError("Cannot remove Elog project", ex.getMessage());
            refresh();
        }
    }

    /** Store {@code project} through the subapp, which rewrites the file, reindexes and refreshes this tree. */
    private boolean save(Project project) {
        return getOwnerSubapp().saveProject(project);
    }

    @Override
    public void onAppConfigChanged() {
        if (toolbar == null || toolbar.isDisposed()) return;
        toolbar.updateFont(getApp().getAppFontDataCfg().toFontData());
        tree.setFont(toolbar.getBarFont());
        statusLine.setFont(toolbar.getBarFont());
        layout(true, true);
    }
}
