package com.sodol.japp.subapps.elog_editor;

import com.sodol.headless_rider.elog.ElogFile;
import com.sodol.headless_rider.elog.ElogWebClient;
import com.sodol.headless_rider.elog.Project;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Form editing every property of one Elog project: name, source directories, the syslib and the
 * engine version that analyzes it. Shared by the New project dialog and the project frame's
 * Properties tab. Validation is live; {@link #onChanged} lets the host enable its OK or Apply
 * button. The default syslib and the engine list come from ElogIdeWeb's last status.
 */
final class ElogProjectForm extends Composite {
    static final int LIST_WIDTH = 480;
    private static final int LIST_HEIGHT = 96;

    private final ElogEditorSubapp subapp;
    private Project original;
    private final List<Path> sources = new ArrayList<>();
    private Runnable onChanged = () -> {};

    private Text nameField;
    private org.eclipse.swt.widgets.List sourceList;
    private Button sourceRemove;
    private Button syslibDefault;
    private Button syslibCustom;
    private Text syslibField;
    private Button syslibBrowse;
    private Combo engineCombo;
    /** Version per combo index; the empty string is the server's default engine. */
    private List<String> engineVersions = List.of();
    private Label message;
    private boolean valid;

    /** {@code original} null edits a new project. */
    ElogProjectForm(Composite parent, ElogEditorSubapp subapp, Project original) {
        super(parent, SWT.NONE);
        this.subapp = subapp;
        this.original = original;
        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        layout.verticalSpacing = 8;
        setLayout(layout);
        createNameRow();
        createSourceGroup();
        createSyslibGroup();
        createEngineRow();
        message = new Label(this, SWT.WRAP);
        GridData messageData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        messageData.widthHint = LIST_WIDTH;
        message.setLayoutData(messageData);
        reset();
    }

    /** Called after every change, once validation ran; query {@link #isValid()} and {@link #build()}. */
    void setOnChanged(Runnable listener) { onChanged = listener == null ? () -> {} : listener; }

    boolean isValid() { return valid; }

    /** Edit another registration of the same project (after a save) and discard pending edits. */
    void setProject(Project project) {
        original = project;
        reset();
    }

    /** True when the form differs from the project it was loaded with. */
    boolean isModified() {
        if (original == null) return true;
        try {
            return !build().equals(original);
        } catch (IllegalArgumentException ex) {
            return true;
        }
    }

    /** Discard edits and show the original project again (an empty form for a new project). */
    void reset() {
        sources.clear();
        if (original != null) sources.addAll(original.roots());
        nameField.setText(original == null ? "" : original.name());
        fillSourceList();
        boolean custom = original != null && original.syslib() != null;
        syslibDefault.setSelection(!custom);
        syslibCustom.setSelection(custom);
        syslibField.setText(custom ? original.syslib().toString() : "");
        fillEngines();
        updateButtons();
        validate();
    }

    private void fillEngines() {
        List<ElogWebClient.EngineInfo> engines = subapp.engines();
        List<String> versions = new ArrayList<>();
        engineCombo.removeAll();
        String defaultVersion = "";
        for (ElogWebClient.EngineInfo engine : engines) if (engine.isDefault()) defaultVersion = engine.version();
        engineCombo.add("Default" + (defaultVersion.isEmpty() ? "   (ElogIdeWeb unreachable)" : "   " + defaultVersion));
        versions.add("");
        for (ElogWebClient.EngineInfo engine : engines) {
            engineCombo.add(engine.version() + (engine.description().isEmpty() ? "" : "   " + engine.description()));
            versions.add(engine.version());
        }
        String wanted = original == null ? "" : original.engine();
        int index = versions.indexOf(wanted);
        if (index < 0) {
            // A version the server does not offer right now: keep it selectable so it is not lost silently.
            engineCombo.add(wanted + "   (not registered in ElogIdeWeb)");
            versions.add(wanted);
            index = versions.size() - 1;
        }
        engineVersions = versions;
        engineCombo.select(index);
    }

    void focusName() {
        nameField.setFocus();
        if (original != null) nameField.selectAll();
    }

    /** Directory picker returning the canonical path, or null when cancelled or unusable. */
    static Path chooseDirectory(Shell parent, ElogEditorSubapp subapp, String title, Path start) {
        DirectoryDialog picker = new DirectoryDialog(parent);
        picker.setText(title);
        if (start != null) picker.setFilterPath(start.toString());
        String selected = picker.open();
        if (selected == null) return null;
        try {
            Path path = ElogFile.canonicalPath(Path.of(selected));
            if (!Files.isDirectory(path)) throw new IOException("Directory is unavailable: " + path);
            return path;
        } catch (IOException | RuntimeException ex) {
            subapp.showError("Cannot use directory", ex.getMessage());
            return null;
        }
    }

    // =========================================================================
    // Building
    // =========================================================================

    private void createNameRow() {
        Composite row = new Composite(this, SWT.NONE);
        row.setLayout(noMarginGrid(2));
        row.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        new Label(row, SWT.NONE).setText("Name");
        nameField = new Text(row, SWT.BORDER);
        nameField.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        nameField.addListener(SWT.Modify, e -> validate());
    }

    private void createSourceGroup() {
        Group group = group("Source directories  (all .elog files below them; a directory may be in several projects)");
        sourceList = new org.eclipse.swt.widgets.List(group, SWT.SINGLE | SWT.BORDER | SWT.V_SCROLL | SWT.H_SCROLL);
        GridData data = new GridData(SWT.FILL, SWT.FILL, true, true);
        data.widthHint = LIST_WIDTH;
        data.heightHint = LIST_HEIGHT;
        sourceList.setLayoutData(data);
        Composite buttons = new Composite(group, SWT.NONE);
        buttons.setLayout(noMarginGrid(1));
        buttons.setLayoutData(new GridData(SWT.FILL, SWT.TOP, false, false));
        button(buttons, "Add...", this::addSource);
        sourceRemove = button(buttons, "Remove", this::removeSource);
        sourceList.addListener(SWT.Selection, e -> updateButtons());
    }

    private void createSyslibGroup() {
        Group group = group("Syslib  (library consulted after the project's own files)");
        ((GridLayout) group.getLayout()).numColumns = 3;
        Path defaultSyslib = subapp.defaultSyslibDir();
        syslibDefault = new Button(group, SWT.RADIO);
        syslibDefault.setText("Use default" + (defaultSyslib == null ? "   (none configured in ElogIdeWeb's Options)" : "   " + defaultSyslib));
        syslibDefault.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 3, 1));
        syslibCustom = new Button(group, SWT.RADIO);
        syslibCustom.setText("Custom");
        syslibField = new Text(group, SWT.BORDER);
        syslibField.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        syslibBrowse = button(group, "Browse...", this::browseSyslib);
        Listener modeChanged = e -> { updateButtons(); validate(); };
        syslibDefault.addListener(SWT.Selection, modeChanged);
        syslibCustom.addListener(SWT.Selection, modeChanged);
        syslibField.addListener(SWT.Modify, e -> validate());
    }

    private void createEngineRow() {
        Composite row = new Composite(this, SWT.NONE);
        row.setLayout(noMarginGrid(2));
        row.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        new Label(row, SWT.NONE).setText("Engine");
        engineCombo = new Combo(row, SWT.DROP_DOWN | SWT.READ_ONLY);
        engineCombo.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        engineCombo.setToolTipText("ElogIdeWeb engine version that indexes and checks this project");
        engineCombo.addListener(SWT.Selection, e -> validate());
    }

    private Group group(String title) {
        Group group = new Group(this, SWT.NONE);
        group.setText(title);
        group.setLayout(new GridLayout(2, false));
        group.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        return group;
    }

    static Button button(Composite parent, String label, Runnable action) {
        Button button = new Button(parent, SWT.PUSH);
        button.setText(label);
        button.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, false, false));
        button.addListener(SWT.Selection, e -> action.run());
        return button;
    }

    static GridLayout noMarginGrid(int columns) {
        GridLayout layout = new GridLayout(columns, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        return layout;
    }

    // =========================================================================
    // Editing
    // =========================================================================

    private void fillSourceList() {
        sourceList.removeAll();
        for (Path path : sources) sourceList.add(path.toString());
    }

    private void addSource() {
        Path start = sources.isEmpty() ? null : sources.get(sources.size() - 1);
        Path directory = chooseDirectory(getShell(), subapp, "Add source directory", start);
        if (directory == null) return;
        if (nameField.getText().isBlank() && directory.getFileName() != null) {
            nameField.setText(directory.getFileName().toString());
        }
        int existing = sources.indexOf(directory);
        if (existing < 0) {
            sources.add(directory);
            sourceList.add(directory.toString());
            existing = sources.size() - 1;
        }
        sourceList.setSelection(existing);
        sourceList.showSelection();
        updateButtons();
        validate();
    }

    private void removeSource() {
        int index = sourceList.getSelectionIndex();
        if (index < 0) return;
        sources.remove(index);
        sourceList.remove(index);
        if (!sources.isEmpty()) sourceList.setSelection(Math.min(index, sources.size() - 1));
        updateButtons();
        validate();
    }

    private void browseSyslib() {
        Path start = null;
        try {
            start = syslibField.getText().isBlank() ? subapp.defaultSyslibDir() : Path.of(syslibField.getText().strip());
        } catch (InvalidPathException ignored) {
            // Start from nowhere in particular.
        }
        Path directory = chooseDirectory(getShell(), subapp, "Syslib directory", start);
        if (directory == null) return;
        syslibCustom.setSelection(true);
        syslibDefault.setSelection(false);
        syslibField.setText(directory.toString());
        updateButtons();
        validate();
    }

    private void updateButtons() {
        sourceRemove.setEnabled(sourceList.getSelectionIndex() >= 0);
        boolean custom = syslibCustom.getSelection();
        syslibField.setEnabled(custom);
        syslibBrowse.setEnabled(custom);
    }

    // =========================================================================
    // Validation and result
    // =========================================================================

    /** The project from the form; throws IllegalArgumentException with a user-facing message when invalid. */
    Project build() {
        String name = nameField.getText().strip();
        if (name.isEmpty()) throw new IllegalArgumentException("Enter a project name.");
        if (sources.isEmpty()) throw new IllegalArgumentException("Add at least one source directory.");
        for (Path source : sources) {
            if (!Files.isDirectory(source)) throw new IllegalArgumentException("Source directory is unavailable: " + source);
        }
        Path syslib = null;
        if (syslibCustom.getSelection()) {
            String text = syslibField.getText().strip();
            if (text.isEmpty()) throw new IllegalArgumentException("Enter a syslib directory or use the default.");
            try {
                syslib = ElogFile.canonicalPath(Path.of(text));
            } catch (IOException | InvalidPathException ex) {
                throw new IllegalArgumentException("Syslib directory is unavailable: " + text);
            }
            if (!Files.isDirectory(syslib)) throw new IllegalArgumentException("Syslib directory is unavailable: " + syslib);
        }
        String id = original == null ? UUID.randomUUID().toString() : original.id();
        int selected = engineCombo.getSelectionIndex();
        String engine = selected < 0 || selected >= engineVersions.size() ? "" : engineVersions.get(selected);
        return new Project(id, name, sources, syslib, engine);
    }

    /** Non-blocking advice for a valid project, or an empty string. */
    private String warning(Project candidate) {
        for (Project other : subapp.projects()) {
            if (!other.id().equals(candidate.id()) && other.name().equalsIgnoreCase(candidate.name())) {
                return "Another project is already named \"" + other.name() + "\".";
            }
        }
        if (candidate.syslib() == null && subapp.defaultSyslibDir() == null) {
            return "No default syslib is configured in ElogIdeWeb's Options; set one there or choose a custom directory.";
        }
        return "";
    }

    private void validate() {
        if (message == null || message.isDisposed()) return;
        try {
            Project candidate = build();
            message.setText(warning(candidate));
            message.setForeground(getDisplay().getSystemColor(SWT.COLOR_DARK_GRAY));
            valid = true;
        } catch (IllegalArgumentException ex) {
            message.setText(ex.getMessage());
            message.setForeground(getDisplay().getSystemColor(SWT.COLOR_RED));
            valid = false;
        }
        onChanged.run();
    }
}
