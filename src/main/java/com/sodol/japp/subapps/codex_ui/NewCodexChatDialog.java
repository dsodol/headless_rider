package com.sodol.japp.subapps.codex_ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.DirectoryDialog;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.MessageBox;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Dialog for creating a new Codex chat: name, working directory, first message (with the
 * project's initial-prompt library), model, reasoning effort, sandbox and approval policy.
 * Sibling of the HeadlessRider NewChatDialog, minus everything Codex has no flag for
 * (system prompt modes, built-in tool allowlist, channel, debug).
 */
public class NewCodexChatDialog {

    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private final Shell parentShell;
    private final Path defaultDirectory;
    private final Map<String, String> initialPromptLibrary;
    private final String defaultInitialPromptName;

    private String name;
    private Path workingDirectory;
    private String initialPrompt;
    private String model;
    private String reasoningEffort;
    private String sandbox;
    private String approval;
    private boolean disableShellTools = true;
    private boolean ok;

    public NewCodexChatDialog(Shell parentShell, Path defaultDirectory,
                              Map<String, String> initialPromptLibrary, String defaultInitialPromptName) {
        this.parentShell = parentShell;
        this.defaultDirectory = defaultDirectory;
        this.initialPromptLibrary = initialPromptLibrary;
        this.defaultInitialPromptName = defaultInitialPromptName;
    }

    /** Opens the dialog. Returns true if the user clicked Create, false if cancelled. */
    public boolean open() {
        Shell shell = new Shell(parentShell, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        shell.setText("New Codex Chat");
        shell.setLayout(new GridLayout(1, false));

        Composite general = new Composite(shell, SWT.NONE);
        general.setLayout(new GridLayout(3, false));
        general.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        // Chat name
        Label nameLabel = new Label(general, SWT.NONE);
        nameLabel.setText("Name:");

        Text nameText = new Text(general, SWT.BORDER);
        GridData nameData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        nameData.horizontalSpan = 2;
        nameText.setLayoutData(nameData);
        if (defaultDirectory != null) {
            nameText.setText(defaultDirectory.getFileName().toString());
            nameText.selectAll();
        }

        // Working directory
        Label dirLabel = new Label(general, SWT.NONE);
        dirLabel.setText("Directory:");

        Text dirText = new Text(general, SWT.BORDER);
        dirText.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        if (defaultDirectory != null) {
            dirText.setText(defaultDirectory.toString());
        }

        Button browseButton = new Button(general, SWT.PUSH);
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

        // First message — per-project library combo
        Label initialPromptLabel = new Label(general, SWT.NONE);
        initialPromptLabel.setText("First message:");

        Combo initialCombo = new Combo(general, SWT.DROP_DOWN | SWT.READ_ONLY);
        GridData initialComboData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        initialComboData.horizontalSpan = 2;
        initialCombo.setLayoutData(initialComboData);

        List<String> initialNames = initialPromptLibrary != null
                ? List.copyOf(initialPromptLibrary.keySet())
                : List.of();
        for (String n : initialNames) {
            initialCombo.add(n);
        }

        // First message — text area
        new Label(general, SWT.NONE); // spacer under the label column

        Text initialPromptText = new Text(general, SWT.BORDER | SWT.MULTI | SWT.WRAP | SWT.V_SCROLL);
        GridData initialData = new GridData(SWT.FILL, SWT.FILL, true, true);
        initialData.horizontalSpan = 2;
        initialData.heightHint = 80;
        initialPromptText.setLayoutData(initialData);

        initialCombo.addListener(SWT.Selection, e -> {
            int idx = initialCombo.getSelectionIndex();
            if (idx >= 0 && idx < initialNames.size()) {
                String text = initialPromptLibrary.get(initialNames.get(idx));
                if (text != null) {
                    initialPromptText.setText(text);
                }
            }
        });

        // Pre-select the project's default first message
        String initialTextDefault = "Hi, this is session start";
        if (defaultInitialPromptName != null) {
            int idx = initialNames.indexOf(defaultInitialPromptName);
            if (idx >= 0) {
                initialCombo.select(idx);
                String text = initialPromptLibrary.get(defaultInitialPromptName);
                if (text != null) {
                    initialTextDefault = text;
                }
            }
        }
        initialPromptText.setText(initialTextDefault);

        // Model — editable so any model name Codex accepts can be typed
        Label modelLabel = new Label(general, SWT.NONE);
        modelLabel.setText("Model:");

        Combo modelCombo = new Combo(general, SWT.DROP_DOWN);
        GridData modelData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        modelData.horizontalSpan = 2;
        modelCombo.setLayoutData(modelData);
        for (String m : CodexUiFrame.MODELS) modelCombo.add(m);
        modelCombo.select(0); // "default" — no -m flag, Codex config decides

        // Reasoning effort
        Label effortLabel = new Label(general, SWT.NONE);
        effortLabel.setText("Reasoning effort:");

        Combo effortCombo = new Combo(general, SWT.DROP_DOWN | SWT.READ_ONLY);
        GridData effortData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        effortData.horizontalSpan = 2;
        effortCombo.setLayoutData(effortData);
        for (String s : CodexUiFrame.REASONING_EFFORTS) effortCombo.add(s);
        effortCombo.select(0);

        // Sandbox policy
        Label sandboxLabel = new Label(general, SWT.NONE);
        sandboxLabel.setText("Sandbox:");

        Combo sandboxCombo = new Combo(general, SWT.DROP_DOWN | SWT.READ_ONLY);
        GridData sandboxData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        sandboxData.horizontalSpan = 2;
        sandboxCombo.setLayoutData(sandboxData);
        for (String s : CodexUiFrame.SANDBOXES) sandboxCombo.add(s);
        sandboxCombo.select(0);

        // Approval policy
        Label approvalLabel = new Label(general, SWT.NONE);
        approvalLabel.setText("Approval:");

        Combo approvalCombo = new Combo(general, SWT.DROP_DOWN | SWT.READ_ONLY);
        GridData approvalData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        approvalData.horizontalSpan = 2;
        approvalCombo.setLayoutData(approvalData);
        for (String s : CodexUiFrame.APPROVALS) approvalCombo.add(s);
        approvalCombo.select(0);

        // Built-in shell tools off by default: the model works through the hr-mcp tools.
        new Label(general, SWT.NONE); // spacer
        Button shellCheck = new Button(general, SWT.CHECK);
        shellCheck.setText("Disable Codex built-in shell tools (MCP tools only)");
        GridData shellData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        shellData.horizontalSpan = 2;
        shellCheck.setLayoutData(shellData);
        shellCheck.setSelection(disableShellTools);

        // ---- Button bar ----
        Composite buttonBar = new Composite(shell, SWT.NONE);
        buttonBar.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, true, false));
        buttonBar.setLayout(new GridLayout(2, true));

        // A blocked user action with no feedback reads as a dead button, so every rejection
        // both logs at ERROR and surfaces here.
        java.util.function.Consumer<String> showError = msg -> {
            MessageBox mb = new MessageBox(shell, SWT.ICON_ERROR | SWT.OK);
            mb.setText("New Codex Chat");
            mb.setMessage(msg);
            mb.open();
        };

        Button createButton = new Button(buttonBar, SWT.PUSH);
        createButton.setText("Create");
        createButton.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        createButton.addListener(SWT.Selection, e -> {
            String n = nameText.getText().trim();
            String d = dirText.getText().trim();

            if (n.isEmpty()) {
                log.error("New Codex Chat rejected: name is empty");
                nameText.setFocus();
                showError.accept("Please enter a chat name.");
                return;
            }

            Path dirPath;
            try {
                dirPath = Path.of(d);
            } catch (InvalidPathException ex) {
                log.error("New Codex Chat rejected: malformed directory path '{}' ({})", d, ex.getMessage());
                dirText.setFocus();
                showError.accept("The directory path is not valid:\n" + d + "\n\n" + ex.getMessage());
                return;
            }

            if (d.isEmpty() || !Files.isDirectory(dirPath)) {
                log.error("New Codex Chat rejected: directory does not exist or is not a folder: '{}'", d);
                dirText.setFocus();
                showError.accept("The working directory does not exist or is not a folder:\n" + d);
                return;
            }

            name = n;
            workingDirectory = dirPath;
            initialPrompt = initialPromptText.getText().trim();
            model = modelCombo.getText().trim();
            if (model.isEmpty()) model = CodexUiFrame.DEFAULT_MODEL;
            reasoningEffort = effortCombo.getText();
            sandbox = sandboxCombo.getText();
            approval = approvalCombo.getText();
            disableShellTools = shellCheck.getSelection();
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

        shell.setDefaultButton(createButton);
        shell.pack();
        shell.setMinimumSize(480, shell.getSize().y);
        shell.setSize(480, shell.getSize().y);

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

    public String getName() { return name; }
    public Path getWorkingDirectory() { return workingDirectory; }
    public String getInitialPrompt() { return initialPrompt; }
    public String getModel() { return model; }
    public String getReasoningEffort() { return reasoningEffort; }
    public String getSandbox() { return sandbox; }
    public String getApproval() { return approval; }
    public boolean isDisableShellTools() { return disableShellTools; }

    private static String shortDirName(String path) {
        if (path == null || path.isEmpty()) return "";
        return Path.of(path).getFileName().toString();
    }
}
