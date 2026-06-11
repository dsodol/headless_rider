package com.sodol.japp.subapps.headless_rider;

import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Dialog;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.List;
import org.eclipse.swt.widgets.MessageBox;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * CRUD dialog for a named prompt library (system prompts, initial prompts).
 * Operates on a working copy; caller commits the result via {@link #getResult}
 * and {@link #getRenames} when {@link #open} returns true.
 */
public class PromptLibraryDialog extends Dialog {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private final LinkedHashMap<String, String> working;
    private final LinkedHashMap<String, String> renames = new LinkedHashMap<>();
    private final String title;
    private final String noun;
    private boolean confirmed;

    private List nameList;
    private Text bodyView;
    private Button editButton;
    private Button renameButton;
    private Button deleteButton;

    /**
     * @param title shell title, e.g. "System Prompts"
     * @param noun  singular label for item dialogs, e.g. "System Prompt"
     */
    public PromptLibraryDialog(Shell parent, Map<String, String> initial, String title, String noun) {
        super(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
        this.working = new LinkedHashMap<>(initial);
        this.title = title;
        this.noun = noun;
    }

    public boolean open() {
        Shell parent = getParent();
        Shell shell = new Shell(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        shell.setText(title);
        shell.setLayout(new GridLayout(2, false));

        nameList = new List(shell, SWT.BORDER | SWT.SINGLE | SWT.V_SCROLL);
        GridData listData = new GridData(SWT.FILL, SWT.FILL, false, true);
        listData.widthHint = 180;
        listData.heightHint = 320;
        nameList.setLayoutData(listData);

        bodyView = new Text(shell, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL | SWT.H_SCROLL | SWT.WRAP | SWT.READ_ONLY);
        GridData bodyData = new GridData(SWT.FILL, SWT.FILL, true, true);
        bodyData.widthHint = 480;
        bodyView.setLayoutData(bodyData);

        Composite buttonBar = new Composite(shell, SWT.NONE);
        GridData buttonBarData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        buttonBarData.horizontalSpan = 2;
        buttonBar.setLayoutData(buttonBarData);
        buttonBar.setLayout(new GridLayout(7, false));

        Button addButton = new Button(buttonBar, SWT.PUSH);
        addButton.setText("Add");

        editButton = new Button(buttonBar, SWT.PUSH);
        editButton.setText("Edit");
        editButton.setEnabled(false);

        renameButton = new Button(buttonBar, SWT.PUSH);
        renameButton.setText("Rename");
        renameButton.setEnabled(false);

        deleteButton = new Button(buttonBar, SWT.PUSH);
        deleteButton.setText("Delete");
        deleteButton.setEnabled(false);

        Composite spacer = new Composite(buttonBar, SWT.NONE);
        spacer.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        Button okButton = new Button(buttonBar, SWT.PUSH);
        okButton.setText("OK");
        GridData okData = new GridData(SWT.FILL, SWT.CENTER, false, false);
        okData.widthHint = 80;
        okButton.setLayoutData(okData);

        Button cancelButton = new Button(buttonBar, SWT.PUSH);
        cancelButton.setText("Cancel");
        GridData cancelData = new GridData(SWT.FILL, SWT.CENTER, false, false);
        cancelData.widthHint = 80;
        cancelButton.setLayoutData(cancelData);

        refreshList(null);

        nameList.addListener(SWT.Selection, e -> updateBodyAndButtons());

        addButton.addListener(SWT.Selection, e -> {
            PromptEditDialog editDialog = new PromptEditDialog(shell, working.keySet(), noun);
            PromptEditDialog.Result r = editDialog.openForAdd();
            if (r != null) {
                working.put(r.name(), r.text());
                refreshList(r.name());
                log.info("Added prompt '{}'", r.name());
            }
        });

        editButton.addListener(SWT.Selection, e -> {
            String name = selectedName();
            if (name == null) return;
            PromptEditDialog editDialog = new PromptEditDialog(shell, working.keySet(), noun);
            PromptEditDialog.Result r = editDialog.openForEdit(name, working.get(name));
            if (r != null) {
                if (!r.name().equals(name)) {
                    renameInPlace(name, r.name());
                    working.put(r.name(), r.text());
                    renames.put(name, r.name());
                } else {
                    working.put(name, r.text());
                }
                refreshList(r.name());
                log.info("Edited prompt '{}'", r.name());
            }
        });

        renameButton.addListener(SWT.Selection, e -> {
            String name = selectedName();
            if (name == null) return;
            String newName = promptForName(shell, name);
            if (newName == null || newName.equals(name)) return;
            if (working.containsKey(newName)) {
                MessageBox box = new MessageBox(shell, SWT.ICON_WARNING | SWT.OK);
                box.setText("Rename");
                box.setMessage("Name '" + newName + "' already exists.");
                box.open();
                return;
            }
            renameInPlace(name, newName);
            renames.put(name, newName);
            refreshList(newName);
            log.info("Renamed prompt '{}' -> '{}'", name, newName);
        });

        deleteButton.addListener(SWT.Selection, e -> {
            String name = selectedName();
            if (name == null) return;
            MessageBox confirm = new MessageBox(shell, SWT.ICON_QUESTION | SWT.YES | SWT.NO);
            confirm.setText("Delete " + noun);
            confirm.setMessage("Delete '" + name + "'?");
            if (confirm.open() == SWT.YES) {
                working.remove(name);
                refreshList(null);
                log.info("Deleted prompt '{}'", name);
            }
        });

        okButton.addListener(SWT.Selection, e -> {
            confirmed = true;
            shell.close();
        });
        cancelButton.addListener(SWT.Selection, e -> {
            confirmed = false;
            shell.close();
        });

        shell.setDefaultButton(okButton);
        shell.pack();
        shell.setMinimumSize(shell.getSize());

        Rectangle parentBounds = parent.getBounds();
        Rectangle shellBounds = shell.getBounds();
        int x = parentBounds.x + (parentBounds.width - shellBounds.width) / 2;
        int y = parentBounds.y + (parentBounds.height - shellBounds.height) / 2;
        shell.setLocation(x, y);

        shell.open();
        Display display = parent.getDisplay();
        while (!shell.isDisposed()) {
            if (!display.readAndDispatch()) {
                display.sleep();
            }
        }
        return confirmed;
    }

    public LinkedHashMap<String, String> getResult() {
        return working;
    }

    /** Map from old-name to final-name for any keys renamed during this dialog session. */
    public LinkedHashMap<String, String> getRenames() {
        return renames;
    }

    private String selectedName() {
        int idx = nameList.getSelectionIndex();
        if (idx < 0) return null;
        return nameList.getItem(idx);
    }

    private void refreshList(String selectName) {
        nameList.removeAll();
        for (String name : working.keySet()) {
            nameList.add(name);
        }
        if (selectName != null) {
            int idx = new ArrayList<>(working.keySet()).indexOf(selectName);
            if (idx >= 0) nameList.select(idx);
        }
        updateBodyAndButtons();
    }

    private void updateBodyAndButtons() {
        String name = selectedName();
        if (name == null) {
            bodyView.setText("");
            editButton.setEnabled(false);
            renameButton.setEnabled(false);
            deleteButton.setEnabled(false);
        } else {
            String text = working.get(name);
            bodyView.setText(text != null ? text : "");
            editButton.setEnabled(true);
            renameButton.setEnabled(true);
            deleteButton.setEnabled(true);
        }
    }

    private void renameInPlace(String oldName, String newName) {
        LinkedHashMap<String, String> rebuilt = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : working.entrySet()) {
            if (e.getKey().equals(oldName)) {
                rebuilt.put(newName, e.getValue());
            } else {
                rebuilt.put(e.getKey(), e.getValue());
            }
        }
        working.clear();
        working.putAll(rebuilt);
    }

    private String promptForName(Shell parent, String initial) {
        Shell shell = new Shell(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
        shell.setText("Rename Prompt");
        shell.setLayout(new GridLayout(2, false));

        Label label = new Label(shell, SWT.NONE);
        label.setText("New name:");

        Text text = new Text(shell, SWT.BORDER);
        GridData textData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        textData.widthHint = 240;
        text.setLayoutData(textData);
        text.setText(initial);
        text.selectAll();

        Composite buttonBar = new Composite(shell, SWT.NONE);
        GridData buttonBarData = new GridData(SWT.RIGHT, SWT.CENTER, false, false);
        buttonBarData.horizontalSpan = 2;
        buttonBar.setLayoutData(buttonBarData);
        buttonBar.setLayout(new GridLayout(2, true));

        Button okButton = new Button(buttonBar, SWT.PUSH);
        okButton.setText("OK");
        GridData okData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        okData.widthHint = 80;
        okButton.setLayoutData(okData);

        Button cancelButton = new Button(buttonBar, SWT.PUSH);
        cancelButton.setText("Cancel");
        GridData cancelData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        cancelData.widthHint = 80;
        cancelButton.setLayoutData(cancelData);

        String[] result = new String[1];
        okButton.addListener(SWT.Selection, e -> {
            result[0] = text.getText().trim();
            shell.close();
        });
        cancelButton.addListener(SWT.Selection, e -> {
            result[0] = null;
            shell.close();
        });

        shell.setDefaultButton(okButton);
        shell.pack();
        Rectangle parentBounds = parent.getBounds();
        Rectangle shellBounds = shell.getBounds();
        shell.setLocation(
                parentBounds.x + (parentBounds.width - shellBounds.width) / 2,
                parentBounds.y + (parentBounds.height - shellBounds.height) / 2);

        shell.open();
        Display display = parent.getDisplay();
        while (!shell.isDisposed()) {
            if (!display.readAndDispatch()) display.sleep();
        }
        return (result[0] == null || result[0].isEmpty()) ? null : result[0];
    }
}
