package com.sodol.japp.subapps.headless_rider;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Dialog for creating a new chat. Captures chat name, working directory, and system prompt.
 */
public class NewChatDialog {

    private final Shell parentShell;
    private final Path defaultDirectory;
    private final Map<String, String> promptLibrary;
    private final String defaultPromptName;
    private final String defaultInitialPrompt;

    private String name;
    private Path workingDirectory;
    private String systemPrompt;
    private String initialPrompt;
    private String model;
    private boolean ok;

    public NewChatDialog(Shell parentShell, Path defaultDirectory,
                         Map<String, String> promptLibrary, String defaultPromptName,
                         String defaultInitialPrompt) {
        this.parentShell = parentShell;
        this.defaultDirectory = defaultDirectory;
        this.promptLibrary = promptLibrary;
        this.defaultPromptName = defaultPromptName;
        this.defaultInitialPrompt = defaultInitialPrompt;
    }

    /**
     * Opens the dialog. Returns true if user clicked OK, false if cancelled.
     */
    public boolean open() {
        Shell shell = new Shell(parentShell, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        shell.setText("New Chat");
        shell.setLayout(new GridLayout(3, false));

        // Chat name
        Label nameLabel = new Label(shell, SWT.NONE);
        nameLabel.setText("Name:");

        Text nameText = new Text(shell, SWT.BORDER);
        GridData nameData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        nameData.horizontalSpan = 2;
        nameText.setLayoutData(nameData);
        if (defaultDirectory != null) {
            nameText.setText(defaultDirectory.getFileName().toString());
            nameText.selectAll();
        }

        // Working directory
        Label dirLabel = new Label(shell, SWT.NONE);
        dirLabel.setText("Directory:");

        Text dirText = new Text(shell, SWT.BORDER);
        dirText.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        if (defaultDirectory != null) {
            dirText.setText(defaultDirectory.toString());
        }

        Button browseButton = new Button(shell, SWT.PUSH);
        browseButton.setText("Browse...");
        browseButton.addListener(SWT.Selection, e -> {
            DirectoryDialog dd = new DirectoryDialog(shell);
            dd.setMessage("Select working directory");
            String current = dirText.getText().trim();
            if (!current.isEmpty()) {
                dd.setFilterPath(current);
            }
            String selected = dd.open();
            if (selected != null) {
                String oldDirName = shortDirName(dirText.getText().trim());
                dirText.setText(selected);
                if (nameText.getText().trim().equals(oldDirName)) {
                    nameText.setText(shortDirName(selected));
                    nameText.selectAll();
                }
            }
        });

        // System prompt — library combo
        Label promptLabel = new Label(shell, SWT.NONE);
        promptLabel.setText("Prompt:");

        Combo promptCombo = new Combo(shell, SWT.DROP_DOWN | SWT.READ_ONLY);
        GridData comboData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        comboData.horizontalSpan = 2;
        promptCombo.setLayoutData(comboData);

        List<String> promptNames = List.copyOf(promptLibrary.keySet());
        for (String pn : promptNames) {
            promptCombo.add(pn);
        }

        // System prompt — text area
        Label promptTextLabel = new Label(shell, SWT.NONE);
        promptTextLabel.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, false, false));
        promptTextLabel.setText("");

        Text promptText = new Text(shell, SWT.BORDER | SWT.MULTI | SWT.WRAP | SWT.V_SCROLL);
        GridData promptTextData = new GridData(SWT.FILL, SWT.FILL, true, true);
        promptTextData.horizontalSpan = 2;
        promptTextData.heightHint = 80;
        promptText.setLayoutData(promptTextData);

        // Combo selection fills the text area
        promptCombo.addListener(SWT.Selection, e -> {
            int idx = promptCombo.getSelectionIndex();
            if (idx >= 0 && idx < promptNames.size()) {
                String selectedName = promptNames.get(idx);
                String text = promptLibrary.get(selectedName);
                if (text != null) {
                    promptText.setText(text);
                }
            }
        });

        // Pre-select default prompt
        if (defaultPromptName != null) {
            int idx = promptNames.indexOf(defaultPromptName);
            if (idx >= 0) {
                promptCombo.select(idx);
                String text = promptLibrary.get(defaultPromptName);
                if (text != null) {
                    promptText.setText(text);
                }
            }
        }

        // Initial prompt
        Label initialPromptLabel = new Label(shell, SWT.NONE);
        initialPromptLabel.setText("Initial:");

        Text initialPromptText = new Text(shell, SWT.BORDER);
        GridData initialData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        initialData.horizontalSpan = 2;
        initialPromptText.setLayoutData(initialData);
        initialPromptText.setText(defaultInitialPrompt != null
                ? defaultInitialPrompt
                : "Hi, this is session start");

        // Model
        Label modelLabel = new Label(shell, SWT.NONE);
        modelLabel.setText("Model:");

        Combo modelCombo = new Combo(shell, SWT.DROP_DOWN | SWT.READ_ONLY);
        GridData modelData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        modelData.horizontalSpan = 2;
        modelCombo.setLayoutData(modelData);
        String[] models = {"opus[1m]", "sonnet[1m]", "opus", "sonnet", "haiku"};
        for (String m : models) modelCombo.add(m);
        modelCombo.select(0); // opus default

        // Buttons
        new Label(shell, SWT.NONE); // spacer

        Composite buttonBar = new Composite(shell, SWT.NONE);
        GridData buttonBarData = new GridData(SWT.RIGHT, SWT.CENTER, false, false);
        buttonBarData.horizontalSpan = 2;
        buttonBar.setLayoutData(buttonBarData);
        buttonBar.setLayout(new GridLayout(2, true));

        Button okButton = new Button(buttonBar, SWT.PUSH);
        okButton.setText("OK");
        okButton.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        okButton.addListener(SWT.Selection, e -> {
            String n = nameText.getText().trim();
            String d = dirText.getText().trim();

            if (n.isEmpty()) {
                nameText.setFocus();
                return;
            }

            if (d.isEmpty() || !Files.isDirectory(Path.of(d))) {
                dirText.setFocus();
                return;
            }

            name = n;
            workingDirectory = Path.of(d);
            systemPrompt = promptText.getText().trim();
            initialPrompt = initialPromptText.getText().trim();
            model = modelCombo.getText();
            ok = true;
            shell.dispose();
        });

        Button cancelButton = new Button(buttonBar, SWT.PUSH);
        cancelButton.setText("Cancel");
        cancelButton.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        cancelButton.addListener(SWT.Selection, e -> {
            ok = false;
            shell.dispose();
        });

        shell.setDefaultButton(okButton);
        shell.pack();
        shell.setMinimumSize(450, shell.getSize().y);
        shell.setSize(450, shell.getSize().y);

        // Center on parent
        var parentBounds = parentShell.getBounds();
        var shellSize = shell.getSize();
        shell.setLocation(
                parentBounds.x + (parentBounds.width - shellSize.x) / 2,
                parentBounds.y + (parentBounds.height - shellSize.y) / 2
        );

        shell.open();
        Display display = shell.getDisplay();
        while (!shell.isDisposed()) {
            if (!display.readAndDispatch()) {
                display.sleep();
            }
        }

        return ok;
    }

    public String getName() {
        return name;
    }

    public Path getWorkingDirectory() {
        return workingDirectory;
    }

    public String getSystemPrompt() {
        return systemPrompt;
    }

    public String getInitialPrompt() {
        return initialPrompt;
    }

    public String getModel() {
        return model;
    }

    private static String shortDirName(String path) {
        if (path == null || path.isEmpty()) return "";
        return Path.of(path).getFileName().toString();
    }
}
