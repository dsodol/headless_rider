package com.sodol.japp.subapps.ucai;

import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.ucai.project.PromptType;
import com.sodol.ucai.project.Project;
import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.project.ProjectDefaults;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.ScrolledComposite;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.DirectoryDialog;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.Spinner;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.widgets.TabFolder;
import org.eclipse.swt.widgets.TabItem;
import org.eclipse.swt.widgets.Text;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Modal project editing, following HR\'s context-command/dialog interaction. */
public final class ProjectPropertiesDialog implements DS_SingleRowCfg {
    @DS_ORM protected int selectedTab;
    @DS_ORM protected int dialogWidth = 680;
    @DS_ORM protected int dialogHeight = 700;
    @DS_ORM protected int dialogX = Integer.MIN_VALUE;
    @DS_ORM protected int dialogY = Integer.MIN_VALUE;
    private final Shell shell;
    private final UcaiSubapp subapp;
    private ProjectCatalog catalog = ProjectCatalog.empty();
    private Project original;
    private final Map<PromptType, PromptLibrariesDialog.Draft> libraries = new java.util.EnumMap<>(PromptType.class);
    private final List<UUID> parentIds = new ArrayList<>();
    private boolean updating;
    private boolean dirty;
    private boolean busy;

    private TabFolder tabs;
    private Text name;
    private Text description;
    private Text primaryDirectory;
    private Combo parent;
    private Spinner nextNumber;
    private Text model;
    private Text instructions;
    private Text mcpDirectories;
    private Text librarySummary;
    private Text effectiveText;
    private Text codexDefaults, claudeDefaults, anthropicDefaults, qwenDefaults;
    private Combo systemPrompt;
    private Combo initialPrompt;
    private Button inheritModel;
    private Button inheritInstructions;
    private Button inheritSystem;
    private Button inheritInitial;
    private Button inheritMcp;
    private Button editLibrary;
    private Button addMcp;
    private Button saveButton;
    private Button cancelButton;

    public ProjectPropertiesDialog(UcaiSubapp subapp, Project project, ProjectCatalog catalog, int tab) {
        this.subapp = subapp;
        loadCfg();
        shell = new Shell(subapp.getApp().getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        shell.setText(project.revision == 0 ? "New Project" : "Project Properties - " + project.name);
        createContent();
        showProject(project, catalog);
        if (tab >= 0) tabs.setSelection(Math.min(tab, tabs.getItemCount() - 1));
        updateEffective();
        shell.setMinimumSize(480, 420);
        Rectangle area = shell.getParent().getMonitor().getClientArea();
        int width = Math.min(Math.max(480, dialogWidth), area.width);
        int height = Math.min(Math.max(420, dialogHeight), area.height);
        Rectangle parentBounds = shell.getParent().getBounds();
        int x = dialogX == Integer.MIN_VALUE ? parentBounds.x + (parentBounds.width - width) / 2 : dialogX;
        int y = dialogY == Integer.MIN_VALUE ? parentBounds.y + (parentBounds.height - height) / 2 : dialogY;
        shell.setBounds(Math.max(area.x, Math.min(x, area.x + area.width - width)),
                Math.max(area.y, Math.min(y, area.y + area.height - height)), width, height);
        shell.addListener(SWT.Close, new Listener() {
            @Override public void handleEvent(Event event) { event.doit = !busy; }
        });
        shell.addListener(SWT.Dispose, new Listener() {
            @Override public void handleEvent(Event event) {
                saveViewState();
                subapp.projectDialogClosed(ProjectPropertiesDialog.this);
            }
        });
    }

    public void open() {
        shell.open();
        if (tabs.getSelectionIndex() == 0) name.setFocus();
    }

    private void createContent() {
        shell.setLayout(new GridLayout(1, false));
        tabs = new TabFolder(shell, SWT.NONE);
        tabs.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        createGeneral(tab("General"));
        createDefaults(tab("Defaults"));
        createPrompts(tab("Prompts"));
        createDirectories(tab("MCP directories"));
        Composite effective = tab("Effective defaults");
        effectiveText = text(effective, true, 350);
        effectiveText.setEditable(false);
        Composite agents = tab("Agent defaults");
        label(agents, "Agent-specific settings override the shared defaults. null inherits the parent; {} clears its agent overrides.");
        label(agents, "Codex defaults (JSON)");
        codexDefaults = text(agents, true, 160);
        watch(codexDefaults);
        label(agents, "Claude defaults (JSON)");
        claudeDefaults = text(agents, true, 160);
        watch(claudeDefaults);
        label(agents, "Claude API defaults (JSON)");
        anthropicDefaults = text(agents, true, 160);
        watch(anthropicDefaults);
        label(agents, "Qwen defaults (JSON)");
        qwenDefaults = text(agents, true, 160);
        watch(qwenDefaults);
        label(agents, "Use session setting names, for example {\"model\":\"opus\",\"developmentTools\":true,\"tools\":[]}. "
                + "Each agent retains its own model, effort, MCP, home, tool and permission choices.");
        tabs.setSelection(Math.max(0, Math.min(selectedTab, tabs.getItemCount() - 1)));
        tabs.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) {
                selectedTab = tabs.getSelectionIndex();
                updateEffective();
                saveCfg();
            }
        });

        Composite buttons = new Composite(shell, SWT.NONE);
        buttons.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, false, false));
        buttons.setLayout(new GridLayout(2, true));
        saveButton = button(buttons, "OK", new Runnable() {
            @Override public void run() {
                if (dirty) subapp.saveProject(ProjectPropertiesDialog.this);
                else shell.close();
            }
        });
        cancelButton = button(buttons, "Cancel", new Runnable() {
            @Override public void run() { shell.close(); }
        });
        GridData okData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        okData.widthHint = 85;
        saveButton.setLayoutData(okData);
        GridData cancelData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        cancelData.widthHint = 85;
        cancelButton.setLayoutData(cancelData);
        shell.setDefaultButton(saveButton);
        shell.addListener(SWT.Traverse, new Listener() {
            @Override public void handleEvent(Event event) {
                if (event.detail == SWT.TRAVERSE_ESCAPE) {
                    event.doit = false;
                    if (!busy) shell.close();
                }
            }
        });
    }

    private Composite tab(String title) {
        TabItem item = new TabItem(tabs, SWT.NONE);
        item.setText(title);
        final ScrolledComposite scroll = new ScrolledComposite(tabs, SWT.H_SCROLL | SWT.V_SCROLL);
        scroll.setExpandHorizontal(true);
        scroll.setExpandVertical(true);
        final Composite content = new Composite(scroll, SWT.NONE);
        content.setLayout(new GridLayout(1, false));
        scroll.setContent(content);
        scroll.addListener(SWT.Resize, new Listener() {
            @Override public void handleEvent(Event event) {
                scroll.setMinSize(content.computeSize(Math.max(280, scroll.getClientArea().width), SWT.DEFAULT));
            }
        });
        item.setControl(scroll);
        return content;
    }

    private void createGeneral(Composite panel) {
        label(panel, "Name");
        name = text(panel, false, 0);
        watch(name);
        label(panel, "Parent project");
        parent = new Combo(panel, SWT.READ_ONLY);
        parent.setLayoutData(fill(false));
        parent.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { changed(); refreshInherited(); }
        });
        label(panel, "Description");
        description = text(panel, true, 85);
        watch(description);
        label(panel, "Primary directory (optional)");
        Composite row = new Composite(panel, SWT.NONE);
        row.setLayout(new GridLayout(2, false));
        row.setLayoutData(fill(false));
        primaryDirectory = text(row, false, 0);
        watch(primaryDirectory);
        button(row, "Browse...", new Runnable() {
            @Override public void run() {
                DirectoryDialog dialog = new DirectoryDialog(shell);
                dialog.setMessage("Choose this project's primary directory");
                String selected = dialog.open();
                if (selected != null) primaryDirectory.setText(selected);
            }
        });
        label(panel, "Leave blank for a project without a primary directory. Changing this value does not move files.");
        label(panel, "Next session number");
        nextNumber = new Spinner(panel, SWT.BORDER);
        nextNumber.setMinimum(1);
        nextNumber.setMaximum(Integer.MAX_VALUE);
        nextNumber.setLayoutData(fill(false));
        nextNumber.addListener(SWT.Modify, changeListener());
    }

    private void createDefaults(Composite panel) {
        label(panel, "Default model");
        inheritModel = inherit(panel, "Use parent model");
        model = text(panel, false, 0);
        model.setMessage("Model name, or blank for no default");
        watch(model);
        label(panel, "Project instructions for new sessions");
        inheritInstructions = inherit(panel, "Use parent instructions");
        instructions = text(panel, true, 230);
        watch(instructions);
        label(panel, "For a subproject, a checked box inherits the parent value. "
                + "An unchecked box uses the value entered here; an empty value clears the default.");
    }

    private void createPrompts(Composite panel) {
        label(panel, "Default system prompt");
        inheritSystem = inherit(panel, "Use parent system prompt");
        systemPrompt = new Combo(panel, SWT.READ_ONLY);
        systemPrompt.setLayoutData(fill(false));
        systemPrompt.addListener(SWT.Selection, changeListener());
        label(panel, "Global prompts are always available. Manage both global libraries from File > UCAI Prompt Libraries.");

        label(panel, "Available prompt libraries");
        librarySummary = text(panel, true, 130);
        librarySummary.setEditable(false);
        editLibrary = button(panel, "Edit project prompt libraries...", new Runnable() {
            @Override public void run() { editProjectPrompts(); }
        });
        label(panel, "Default initial prompt");
        inheritInitial = inherit(panel, "Use parent default initial prompt");
        initialPrompt = new Combo(panel, SWT.READ_ONLY);
        initialPrompt.setLayoutData(fill(false));
        initialPrompt.addListener(SWT.Selection, changeListener());
        label(panel, "Project prompts are added alongside global and ancestor prompts. Default selection is independent of library availability.");
    }

    private void createDirectories(Composite panel) {
        label(panel, "Default additional MCP directories for new sessions");
        inheritMcp = inherit(panel, "Use parent MCP directories");
        mcpDirectories = text(panel, true, 240);
        watch(mcpDirectories);
        addMcp = button(panel, "Add directory...", new Runnable() {
            @Override public void run() {
                DirectoryDialog dialog = new DirectoryDialog(shell);
                dialog.setMessage("Choose an additional MCP directory");
                String selected = dialog.open();
                if (selected != null) {
                    String existing = mcpDirectories.getText().stripTrailing();
                    mcpDirectories.setText(existing + (existing.isEmpty() ? "" : "\n") + selected);
                }
            }
        });
        label(panel, "One absolute path per line. Edit or remove lines to change the list. "
                + "Uncheck inheritance and clear the list to use no additional directories. "
                + "The optional primary directory is stored separately.");
    }

    private Button inherit(Composite panel, String caption) {
        Button button = new Button(panel, SWT.CHECK);
        button.setText(caption);
        button.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { changed(); refreshInherited(); }
        });
        return button;
    }

    private void label(Composite panel, String value) {
        Label label = new Label(panel, SWT.WRAP);
        label.setText(value);
        label.setLayoutData(fill(false));
    }

    private Text text(Composite panel, boolean multiline, int height) {
        Text text = new Text(panel, SWT.BORDER | (multiline ? SWT.MULTI | SWT.V_SCROLL | SWT.WRAP : SWT.SINGLE));
        GridData data = fill(multiline);
        if (height > 0) data.heightHint = height;
        text.setLayoutData(data);
        return text;
    }

    private GridData fill(boolean vertical) {
        return new GridData(SWT.FILL, vertical ? SWT.FILL : SWT.CENTER, true, vertical);
    }

    private Button button(Composite panel, String title, final Runnable action) {
        Button button = new Button(panel, SWT.PUSH);
        button.setText(title);
        button.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { action.run(); }
        });
        return button;
    }

    private Listener changeListener() {
        return new Listener() {
            @Override public void handleEvent(Event event) { changed(); }
        };
    }

    private void watch(Text text) {
        text.addListener(SWT.Modify, changeListener());
    }

    private void changed() {
        if (updating || original == null) return;
        dirty = true;
        updateButtons();
        if (tabs.getSelectionIndex() == 4) updateEffective();
    }

    public void showProject(Project project, ProjectCatalog catalog) {
        this.catalog = catalog;
        original = project == null ? null : project.copy();
        for (PromptType type : PromptType.values())
            libraries.put(type, new PromptLibrariesDialog.Draft(original == null ? Map.of() : type.library(original.defaults)));
        updating = true;
        try {
            if (original == null) {
                name.setText("");
                description.setText("");
                primaryDirectory.setText("");
                parent.removeAll();
                nextNumber.setSelection(1);
                model.setText("");
                instructions.setText("");
                mcpDirectories.setText("");
                librarySummary.setText("");
                systemPrompt.removeAll();
                initialPrompt.removeAll();
                effectiveText.setText("");
                codexDefaults.setText("null");
                claudeDefaults.setText("null");
                anthropicDefaults.setText("null");
                qwenDefaults.setText("null");
            } else {
                ProjectCatalog preview = catalog.with(original);
                ProjectDefaults effective = preview.effective(original.id);
                name.setText(original.name);
                description.setText(original.description);
                primaryDirectory.setText(value(original.primaryDirectory));
                nextNumber.setSelection(original.nextSessionNumber);
                parent.removeAll();
                parentIds.clear();
                parent.add("(No parent)");
                parentIds.add(null);
                for (Project possible : catalog.projects.values()) {
                    if (preview.isWithin(possible.id, original.id)) continue;
                    parent.add(catalog.displayPath(possible.id) + (catalog.isArchived(possible.id) ? " [archived]" : ""));
                    parentIds.add(possible.id);
                }
                parent.select(Math.max(0, parentIds.indexOf(original.parentId)));
                ProjectDefaults defaults = original.defaults;
                codexDefaults.setText(json(defaults.codex));
                claudeDefaults.setText(json(defaults.claude));
                anthropicDefaults.setText(json(defaults.anthropic));
                qwenDefaults.setText(json(defaults.qwen));
                inheritModel.setSelection(defaults.model == null);
                model.setText(defaults.model == null ? effective.model : defaults.model);
                inheritInstructions.setSelection(defaults.instructions == null);
                instructions.setText(defaults.instructions == null ? effective.instructions : defaults.instructions);
                inheritSystem.setSelection(defaults.systemPrompt == null);
                options(systemPrompt, preview, PromptType.SYSTEM, effective.systemPrompt, effective.systemPromptSource);
                inheritInitial.setSelection(defaults.initialPrompt == null);
                options(initialPrompt, preview, PromptType.INITIAL, effective.initialPrompt, effective.initialPromptSource);
                inheritMcp.setSelection(defaults.mcpDirectories == null);
                mcpDirectories.setText(String.join("\n", defaults.mcpDirectories == null ? effective.mcpDirectories : defaults.mcpDirectories));
            }
            dirty = original != null && original.revision == 0;
        } finally {
            updating = false;
        }
        refreshInherited();
        updateButtons();
    }

    private void refreshInherited() {
        if (updating || original == null) return;
        updating = true;
        try {
            boolean hasParent = parent.getSelectionIndex() > 0;
            for (Button checkbox : List.of(inheritModel, inheritInstructions, inheritSystem, inheritInitial, inheritMcp)) {
                checkbox.setVisible(hasParent);
                GridData data = checkbox.getLayoutData() instanceof GridData grid ? grid : new GridData();
                data.exclude = !hasParent;
                checkbox.setLayoutData(data);
                if (!hasParent) checkbox.setSelection(false);
                checkbox.getParent().layout(true, true);
            }
            Project draft = readProject();
            ProjectCatalog preview = catalog.with(draft);
            ProjectDefaults effective = preview.effective(draft.id);
            if (inheritModel.getSelection()) model.setText(effective.model);
            if (inheritInstructions.getSelection()) instructions.setText(effective.instructions);
            if (inheritMcp.getSelection()) mcpDirectories.setText(String.join("\n", effective.mcpDirectories));
            options(systemPrompt, preview, PromptType.SYSTEM, effective.systemPrompt, effective.systemPromptSource);
            options(initialPrompt, preview, PromptType.INITIAL, effective.initialPrompt, effective.initialPromptSource);
            librarySummary.setText("System prompts: " + display(String.join(", ", preview.promptBodies(draft.id, PromptType.SYSTEM).keySet()))
                    + "\n\nInitial prompts: " + display(String.join(", ", preview.promptBodies(draft.id, PromptType.INITIAL).keySet())));
            model.setEnabled(!inheritModel.getSelection());
            instructions.setEnabled(!inheritInstructions.getSelection());
            systemPrompt.setEnabled(!inheritSystem.getSelection());
            initialPrompt.setEnabled(!inheritInitial.getSelection());
            mcpDirectories.setEnabled(!inheritMcp.getSelection());
            addMcp.setEnabled(!inheritMcp.getSelection());
        } catch (Exception error) {
            effectiveText.setText(value(error.getMessage()));
        } finally {
            updating = false;
        }
        updateEffective();
    }

    private void editProjectPrompts() {
        try {
            Project before = readProject();
            ProjectCatalog preview = catalog.with(before);
            ProjectDefaults effective = preview.effective(before.id);
            Map<PromptType, ProjectCatalog.Prompt> selections = new java.util.EnumMap<>(PromptType.class);
            for (PromptType type : PromptType.values())
                selections.put(type, preview.resolvePrompt(before.id, type, type.selection(effective), type.source(effective)));
            PromptLibrariesDialog dialog = new PromptLibrariesDialog(shell,
                    "Project Prompt Libraries - " + (before.name.isBlank() ? "New project" : before.name),
                    libraries.get(PromptType.SYSTEM), libraries.get(PromptType.INITIAL));
            if (!dialog.open()) return;
            for (PromptType type : PromptType.values()) {
                PromptLibrariesDialog.Draft previous = libraries.put(type, dialog.draft(type));
                ProjectCatalog.Prompt selected = selections.get(type);
                if (selected == null || !before.id.toString().equals(selected.source())) continue;
                String next = dialog.draft(type).changesSince(previous).getOrDefault(selected.name(), selected.name());
                if (!next.equals(selected.name())) {
                    Button inherit = type == PromptType.SYSTEM ? inheritSystem : inheritInitial;
                    inherit.setSelection(false);
                    Project draft = readProject();
                    options(type == PromptType.SYSTEM ? systemPrompt : initialPrompt, catalog.with(draft), type,
                            next, next.isEmpty() ? null : before.id.toString());
                }
            }
            changed();
            refreshInherited();
        } catch (Exception error) {
            updating = false;
            subapp.showError(error);
        }
    }

    private void options(Combo combo, ProjectCatalog preview, PromptType type, String name, String source) {
        List<ProjectCatalog.Prompt> values = new ArrayList<>();
        values.add(null);
        combo.removeAll();
        combo.add("(None)");
        ProjectCatalog.Prompt selected = preview.resolvePrompt(original.id, type, name, source);
        int index = 0;
        for (ProjectCatalog.Prompt prompt : preview.availablePrompts(original.id, type).values()) {
            values.add(prompt);
            String owner = prompt.source().equals("global") ? "Global" : "Project: " + preview.displayPath(UUID.fromString(prompt.source()));
            combo.add(prompt.name() + " — " + owner);
            if (selected != null && selected.source().equals(prompt.source()) && selected.name().equals(prompt.name()))
                index = values.size() - 1;
        }
        if (name != null && !name.isEmpty() && selected == null) {
            values.add(new ProjectCatalog.Prompt(source, name, ""));
            combo.add("(Missing: " + name + ")");
            index = values.size() - 1;
        }
        combo.setData("values", values);
        combo.select(index);
    }

    @SuppressWarnings("unchecked")
    private void readSelection(ProjectDefaults defaults, PromptType type, Combo combo, Button inherit) {
        if (inherit.getSelection()) { type.select(defaults, null, null); return; }
        List<ProjectCatalog.Prompt> values = (List<ProjectCatalog.Prompt>) combo.getData("values");
        int index = combo.getSelectionIndex();
        ProjectCatalog.Prompt prompt = values == null || index < 0 ? null : values.get(index);
        type.select(defaults, prompt == null ? "" : prompt.name(), prompt == null ? null : prompt.source());
    }

    public Project readProject() {
        if (original == null) return null;
        Project result = original.copy();
        result.name = name.getText();
        result.description = description.getText();
        result.primaryDirectory = primaryDirectory.getText().isBlank() ? null : primaryDirectory.getText();
        int selectedParent = parent.getSelectionIndex();
        result.parentId = selectedParent < 0 ? null : parentIds.get(selectedParent);
        result.nextSessionNumber = nextNumber.getSelection();
        ProjectDefaults defaults = result.defaults;
        defaults.model = inheritModel.getSelection() ? null : model.getText();
        defaults.instructions = inheritInstructions.getSelection() ? null : instructions.getText();
        readSelection(defaults, PromptType.SYSTEM, systemPrompt, inheritSystem);
        defaults.systemPrompts = libraries.get(PromptType.SYSTEM).values();
        defaults.initialPrompts = libraries.get(PromptType.INITIAL).values();
        readSelection(defaults, PromptType.INITIAL, initialPrompt, inheritInitial);
        defaults.mcpDirectories = inheritMcp.getSelection() ? null
                : new ArrayList<>(Arrays.asList(mcpDirectories.getText().split("\\R")));
        defaults.codex = parseAgentDefaults(codexDefaults);
        defaults.claude = parseAgentDefaults(claudeDefaults);
        defaults.anthropic = parseAgentDefaults(anthropicDefaults);
        defaults.qwen = parseAgentDefaults(qwenDefaults);
        return result;
    }

    private static String json(Object value) {
        try { return new com.fasterxml.jackson.databind.ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(value); }
        catch (Exception error) { throw new IllegalArgumentException("Invalid agent defaults", error); }
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode parseAgentDefaults(Text text) {
        try { return new com.fasterxml.jackson.databind.ObjectMapper().readValue(text.getText().isBlank() ? "null" : text.getText(), com.fasterxml.jackson.databind.node.ObjectNode.class); }
        catch (Exception error) { throw new IllegalArgumentException("Agent defaults must be a JSON object or null: " + error.getMessage(), error); }
    }

    private void updateEffective() {
        if (original == null || effectiveText == null) return;
        try {
            Project draft = readProject();
            ProjectCatalog preview = catalog.with(draft);
            ProjectDefaults effective = preview.effective(draft.id);
            ProjectCatalog.Prompt selectedSystem = preview.resolvePrompt(draft.id, PromptType.SYSTEM, effective.systemPrompt, effective.systemPromptSource);
            ProjectCatalog.Prompt selectedInitial = preview.resolvePrompt(draft.id, PromptType.INITIAL, effective.initialPrompt, effective.initialPromptSource);
            String systemBody = selectedSystem == null ? "" : selectedSystem.body();
            String initialBody = selectedInitial == null ? "" : selectedInitial.body();
            effectiveText.setText("Primary directory\n" + display(draft.primaryDirectory)
                    + "\n\nModel\n" + display(effective.model)
                    + "\n\nProject instructions\n" + display(effective.instructions)
                    + "\n\nSystem prompt\n" + display(effective.systemPrompt)
                    + (systemBody.isEmpty() ? "" : "\n" + systemBody)
                    + "\n\nInitial prompt library\n" + display(String.join(", ", preview.promptBodies(draft.id, PromptType.INITIAL).keySet()))
                    + "\n\nDefault initial prompt\n" + display(effective.initialPrompt)
                    + (initialBody.isEmpty() ? "" : "\n" + initialBody)
                    + "\n\nAdditional MCP directories\n" + display(String.join("\n", effective.mcpDirectories))
                    + "\n\nCodex defaults\n" + json(effective.codex)
                    + "\n\nClaude defaults\n" + json(effective.claude)
                    + "\n\nClaude API defaults\n" + json(effective.anthropic)
                    + "\n\nQwen defaults\n" + json(effective.qwen)
                    + "\n\nNext session number\n" + draft.nextSessionNumber);
        } catch (Exception error) {
            effectiveText.setText("Unable to resolve defaults: " + value(error.getMessage()));
        }
    }

    private String value(String text) { return text == null ? "" : text; }
    private String display(String text) { return text == null || text.isBlank() ? "(None)" : text; }

    private void updateButtons() {
        tabs.setEnabled(!busy);
        saveButton.setEnabled(!busy);
        cancelButton.setEnabled(!busy);
    }

    public void setBusy(boolean busy) {
        if (shell.isDisposed()) return;
        this.busy = busy;
        updateButtons();
    }

    public UUID projectId() { return original.id; }
    public Map<String, String> initialPromptRenames() { return libraries.get(PromptType.INITIAL).renames(); }
    public Map<String, String> systemPromptRenames() { return libraries.get(PromptType.SYSTEM).renames(); }
    public Shell getShell() { return shell; }
    public boolean isDisposed() { return shell.isDisposed(); }
    public void saved() { if (!shell.isDisposed()) shell.dispose(); }

    private void saveViewState() {
        Rectangle bounds = shell.getBounds();
        dialogX = bounds.x;
        dialogY = bounds.y;
        dialogWidth = bounds.width;
        dialogHeight = bounds.height;
        selectedTab = tabs.getSelectionIndex();
        saveCfg();
    }
}
