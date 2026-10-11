package com.sodol.japp.subapps.ucai;

import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.japp.subapps.headless_rider.PromptEditDialog;
import com.sodol.ucai.project.PromptType;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Both prompt libraries in one editor. Entry identity survives renames and name reuse within the draft. */
public final class PromptLibrariesDialog implements DS_SingleRowCfg {
    @DS_ORM protected int dialogWidth = 760;
    @DS_ORM protected int dialogHeight = 540;
    @DS_ORM protected int selectedTab;
    private final Shell shell;
    private final TabFolder tabs;
    private final Map<PromptType, Draft> drafts = new EnumMap<>(PromptType.class);
    private boolean confirmed;

    public static final class Draft {
        private record Entry(String name, String body) { }
        private final Map<UUID, Entry> entries = new LinkedHashMap<>();
        private final Map<UUID, String> originals = new LinkedHashMap<>();

        public Draft(Map<String, String> library) {
            if (library != null) for (var entry : library.entrySet()) {
                UUID id = UUID.randomUUID();
                entries.put(id, new Entry(entry.getKey(), entry.getValue()));
                originals.put(id, entry.getKey());
            }
        }

        public Draft copy() {
            Draft copy = new Draft(Map.of());
            copy.entries.putAll(entries);
            copy.originals.putAll(originals);
            return copy;
        }

        public Map<String, String> values() {
            Map<String, String> result = new LinkedHashMap<>();
            for (Entry entry : entries.values()) result.put(entry.name(), entry.body());
            return result;
        }

        public Map<String, String> renames() { return renamesFrom(originals); }

        public Map<String, String> changesSince(Draft previous) {
            Map<UUID, String> names = new LinkedHashMap<>();
            for (var entry : previous.entries.entrySet()) names.put(entry.getKey(), entry.getValue().name());
            return renamesFrom(names);
        }

        private Map<String, String> renamesFrom(Map<UUID, String> names) {
            Map<String, String> result = new LinkedHashMap<>();
            for (var original : names.entrySet()) {
                Entry current = entries.get(original.getKey());
                String name = current == null ? "" : current.name();
                if (!original.getValue().equals(name)) result.put(original.getValue(), name);
            }
            return result;
        }

        public void put(String previousName, String name, String body) {
            if (name == null || name.isBlank() || body == null || body.isBlank())
                throw new IllegalArgumentException("Prompts need a name and body.");
            UUID id = null;
            for (var entry : entries.entrySet()) {
                if (entry.getValue().name().equals(previousName)) id = entry.getKey();
                if (entry.getValue().name().equals(name) && !name.equals(previousName))
                    throw new IllegalArgumentException("A prompt with that name already exists.");
            }
            if (previousName != null && id == null) throw new IllegalArgumentException("Prompt no longer exists.");
            entries.put(id == null ? UUID.randomUUID() : id, new Entry(name, body));
        }

        public void remove(String name) {
            UUID found = null;
            for (var entry : entries.entrySet()) if (entry.getValue().name().equals(name)) found = entry.getKey();
            if (found != null) entries.remove(found);
        }
    }

    public PromptLibrariesDialog(Shell parent, String title, Draft systems, Draft initials) {
        loadCfg();
        drafts.put(PromptType.SYSTEM, systems.copy());
        drafts.put(PromptType.INITIAL, initials.copy());
        shell = new Shell(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        shell.setText(title);
        shell.setLayout(new GridLayout(1, false));
        tabs = new TabFolder(shell, SWT.NONE);
        tabs.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        for (PromptType type : PromptType.values()) createTab(type);
        tabs.setSelection(Math.max(0, Math.min(selectedTab, tabs.getItemCount() - 1)));
        Composite actions = new Composite(shell, SWT.NONE);
        actions.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, false, false));
        actions.setLayout(new GridLayout(2, true));
        Button ok = button(actions, "OK", new Runnable() {
            @Override public void run() { confirmed = true; shell.close(); }
        });
        button(actions, "Cancel", new Runnable() {
            @Override public void run() { shell.close(); }
        });
        shell.setDefaultButton(ok);
        shell.setMinimumSize(540, 360);
        Rectangle area = parent.getMonitor().getClientArea();
        shell.setSize(Math.min(Math.max(540, dialogWidth), area.width), Math.min(Math.max(360, dialogHeight), area.height));
        Rectangle bounds = parent.getBounds(), size = shell.getBounds();
        shell.setLocation(Math.max(area.x, Math.min(bounds.x + (bounds.width - size.width) / 2, area.x + area.width - size.width)),
                Math.max(area.y, Math.min(bounds.y + (bounds.height - size.height) / 2, area.y + area.height - size.height)));
        shell.addListener(SWT.Dispose, new Listener() {
            @Override public void handleEvent(Event event) {
                dialogWidth = shell.getSize().x;
                dialogHeight = shell.getSize().y;
                selectedTab = tabs.getSelectionIndex();
                saveCfg();
            }
        });
    }

    private void createTab(final PromptType type) {
        TabItem tab = new TabItem(tabs, SWT.NONE);
        tab.setText(type.label + " prompts");
        Composite panel = new Composite(tabs, SWT.NONE);
        panel.setLayout(new GridLayout(2, false));
        tab.setControl(panel);
        final org.eclipse.swt.widgets.List names = new org.eclipse.swt.widgets.List(panel, SWT.BORDER | SWT.V_SCROLL);
        GridData nameData = new GridData(SWT.FILL, SWT.FILL, false, true);
        nameData.widthHint = 210;
        names.setLayoutData(nameData);
        final Text body = new Text(panel, SWT.BORDER | SWT.MULTI | SWT.WRAP | SWT.V_SCROLL | SWT.READ_ONLY);
        body.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        names.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) {
                body.setText(drafts.get(type).values().getOrDefault(selected(names), ""));
            }
        });
        Composite actions = new Composite(panel, SWT.NONE);
        GridData actionData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        actionData.horizontalSpan = 2;
        actions.setLayoutData(actionData);
        actions.setLayout(new GridLayout(3, false));
        button(actions, "Add...", new Runnable() {
            @Override public void run() { edit(type, names, body, null); }
        });
        button(actions, "Edit / Rename...", new Runnable() {
            @Override public void run() {
                String name = selected(names);
                if (name != null) edit(type, names, body, name);
            }
        });
        button(actions, "Delete", new Runnable() {
            @Override public void run() {
                String name = selected(names);
                if (name == null) return;
                MessageBox question = new MessageBox(shell, SWT.ICON_QUESTION | SWT.YES | SWT.NO);
                question.setText("Delete prompt");
                question.setMessage("Delete '" + name + "'?");
                if (question.open() == SWT.YES) {
                    drafts.get(type).remove(name);
                    refresh(type, names, body, null);
                }
            }
        });
        names.addListener(SWT.DefaultSelection, new Listener() {
            @Override public void handleEvent(Event event) {
                String name = selected(names);
                if (name != null) edit(type, names, body, name);
            }
        });
        refresh(type, names, body, null);
    }

    private void edit(PromptType type, org.eclipse.swt.widgets.List names, Text body, String name) {
        Draft draft = drafts.get(type);
        PromptEditDialog editor = new PromptEditDialog(shell, draft.values().keySet(), type.label + " Prompt");
        PromptEditDialog.Result result = name == null ? editor.openForAdd() : editor.openForEdit(name, draft.values().get(name));
        if (result != null) {
            draft.put(name, result.name(), result.text());
            refresh(type, names, body, result.name());
        }
    }

    private String selected(org.eclipse.swt.widgets.List names) {
        return names.getSelectionCount() == 0 ? null : names.getSelection()[0];
    }

    private void refresh(PromptType type, org.eclipse.swt.widgets.List names, Text body, String selected) {
        names.setItems(drafts.get(type).values().keySet().toArray(String[]::new));
        if (selected != null) names.setSelection(new String[] { selected });
        body.setText(drafts.get(type).values().getOrDefault(selected, ""));
    }

    private Button button(Composite parent, String title, final Runnable action) {
        Button button = new Button(parent, SWT.PUSH);
        button.setText(title);
        button.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { action.run(); }
        });
        return button;
    }

    public Draft draft(PromptType type) { return drafts.get(type); }

    public boolean open() {
        shell.open();
        Display display = shell.getDisplay();
        while (!shell.isDisposed()) if (!display.readAndDispatch()) display.sleep();
        return confirmed;
    }
}
