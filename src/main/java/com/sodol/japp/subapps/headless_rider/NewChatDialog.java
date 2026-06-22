package com.sodol.japp.subapps.headless_rider;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Dialog for creating a new chat. Captures chat name, working directory, system prompt, and
 * (on the Tools tab) the allowed Claude Code built-in tools for the session.
 */
public class NewChatDialog {

    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private final Shell parentShell;
    private final Path defaultDirectory;
    private final Map<String, String> promptLibrary;
    private final String defaultPromptName;
    private final Map<String, String> initialPromptLibrary;
    private final String defaultInitialPromptName;

    private String name;
    private Path workingDirectory;
    private String systemPrompt;
    private String initialPrompt;
    private String model;
    private SystemPromptMode promptMode = SystemPromptMode.REPLACE;
    private boolean debug;
    private List<String> allowedTools = CcBuiltinTools.DEFAULT;
    private boolean channelEnabled = true;
    private SessionKind sessionKind = SessionKind.HR;
    private boolean ok;

    public NewChatDialog(Shell parentShell, Path defaultDirectory,
                         Map<String, String> promptLibrary, String defaultPromptName,
                         Map<String, String> initialPromptLibrary, String defaultInitialPromptName) {
        this.parentShell = parentShell;
        this.defaultDirectory = defaultDirectory;
        this.promptLibrary = promptLibrary;
        this.defaultPromptName = defaultPromptName;
        this.initialPromptLibrary = initialPromptLibrary;
        this.defaultInitialPromptName = defaultInitialPromptName;
    }

    /**
     * Opens the dialog. Returns true if user clicked OK, false if cancelled.
     */
    public boolean open() {
        Shell shell = new Shell(parentShell, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        shell.setText("New Chat");
        shell.setLayout(new GridLayout(1, false));

        TabFolder tabFolder = new TabFolder(shell, SWT.TOP);
        tabFolder.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        // ---- General tab: the existing fields ----
        TabItem generalTab = new TabItem(tabFolder, SWT.NONE);
        generalTab.setText("General");
        Composite general = new Composite(tabFolder, SWT.NONE);
        general.setLayout(new GridLayout(3, false));
        generalTab.setControl(general);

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

        // System prompt — library combo
        Label promptLabel = new Label(general, SWT.NONE);
        promptLabel.setText("System prompt:");

        Combo promptCombo = new Combo(general, SWT.DROP_DOWN | SWT.READ_ONLY);
        GridData comboData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        comboData.horizontalSpan = 2;
        promptCombo.setLayoutData(comboData);

        List<String> promptNames = List.copyOf(promptLibrary.keySet());
        for (String pn : promptNames) {
            promptCombo.add(pn);
        }

        // System prompt — text area
        Label promptTextLabel = new Label(general, SWT.NONE);
        promptTextLabel.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, false, false));
        promptTextLabel.setText("");

        Text promptText = new Text(general, SWT.BORDER | SWT.MULTI | SWT.WRAP | SWT.V_SCROLL);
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
        GridData initialData = new GridData(SWT.FILL, SWT.FILL, true, false);
        initialData.horizontalSpan = 2;
        initialData.heightHint = 60;
        initialPromptText.setLayoutData(initialData);

        // Combo selection fills the text area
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

        // Model
        Label modelLabel = new Label(general, SWT.NONE);
        modelLabel.setText("Model:");

        Combo modelCombo = new Combo(general, SWT.DROP_DOWN | SWT.READ_ONLY);
        GridData modelData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        modelData.horizontalSpan = 2;
        modelCombo.setLayoutData(modelData);
        for (String m : HeadlessRiderFrame.MODELS) modelCombo.add(m);
        modelCombo.select(0); // "default" — no --model flag, Claude Code chooses

        // System prompt mode — how the custom prompt is applied to the claude CLI.
        Label modeLabel = new Label(general, SWT.NONE);
        modeLabel.setText("Apply as:");

        Combo modeCombo = new Combo(general, SWT.DROP_DOWN | SWT.READ_ONLY);
        GridData modeComboData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        modeComboData.horizontalSpan = 2;
        modeCombo.setLayoutData(modeComboData);
        // Index order parallels modeValues below.
        final SystemPromptMode[] modeValues = {
                SystemPromptMode.REPLACE, SystemPromptMode.APPEND, SystemPromptMode.NONE};
        modeCombo.add("Replace Claude Code default system prompt");
        modeCombo.add("Append to Claude Code default system prompt");
        modeCombo.add("None (use Claude Code default system prompt)");
        modeCombo.select(0); // REPLACE — preserves prior default

        // When NONE is selected the custom prompt is ignored; grey out its controls.
        modeCombo.addListener(SWT.Selection, e -> {
            boolean usePrompt = modeValues[modeCombo.getSelectionIndex()] != SystemPromptMode.NONE;
            promptCombo.setEnabled(usePrompt);
            promptText.setEnabled(usePrompt);
        });

        // Debug flag
        new Label(general, SWT.NONE); // spacer
        Button debugCheck = new Button(general, SWT.CHECK);
        debugCheck.setText("Debug (pass --debug to Claude Code)");
        GridData debugData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        debugData.horizontalSpan = 2;
        debugCheck.setLayoutData(debugData);

        // ---- Tools tab: allowed built-in tools (consumed by CC UI sessions) ----
        TabItem toolsTab = new TabItem(tabFolder, SWT.NONE);
        toolsTab.setText("Tools");
        Composite toolsPanel = new Composite(tabFolder, SWT.NONE);
        toolsPanel.setLayout(new GridLayout(1, false));
        toolsTab.setControl(toolsPanel);

        Label toolsHint = new Label(toolsPanel, SWT.WRAP);
        toolsHint.setText("Allowed Claude Code built-in tools (CC UI sessions).");
        toolsHint.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        BuiltinToolsSelector toolsSelector = new BuiltinToolsSelector(toolsPanel, SWT.NONE,
                CcBuiltinTools.DEFAULT);
        toolsSelector.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        // Channel: let the app push messages into the running CC session (CC UI only).
        Button channelCheck = new Button(toolsPanel, SWT.CHECK);
        channelCheck.setText("Enable channel (let the app push messages into this CC session)");
        channelCheck.setLayoutData(new GridData(SWT.FILL, SWT.BOTTOM, true, false));
        channelCheck.setSelection(channelEnabled); // on by default

        // ---- Button bar (below the tabs) ----
        Composite buttonBar = new Composite(shell, SWT.NONE);
        buttonBar.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, true, false));
        buttonBar.setLayout(new GridLayout(3, true));

        // Shows a modal error dialog for a rejected New Chat field. A blocked user action
        // with no feedback reads as a dead button, so every rejection both logs at ERROR
        // and surfaces here.
        java.util.function.Consumer<String> showError = msg -> {
            MessageBox mb = new MessageBox(shell, SWT.ICON_ERROR | SWT.OK);
            mb.setText("New Chat");
            mb.setMessage(msg);
            mb.open();
        };

        // Shared validation + field capture; returns false (and focuses the offending
        // field) when invalid. Each kind button differs only in the SessionKind it sets.
        BooleanSupplier capture = () -> {
            String n = nameText.getText().trim();
            String d = dirText.getText().trim();

            if (n.isEmpty()) {
                log.error("New Chat rejected: name is empty");
                tabFolder.setSelection(0);
                nameText.setFocus();
                showError.accept("Please enter a chat name.");
                return false;
            }

            // Guard the parse: a malformed path string throws InvalidPathException, which
            // previously escaped this listener to SWT's handler (stderr, not the log) and
            // left the dialog silently open. Now it is a logged, handled rejection.
            Path dirPath;
            try {
                dirPath = Path.of(d);
            } catch (InvalidPathException ex) {
                log.error("New Chat rejected: malformed directory path '{}' ({})", d, ex.getMessage());
                tabFolder.setSelection(0);
                dirText.setFocus();
                showError.accept("The directory path is not valid:\n" + d + "\n\n" + ex.getMessage());
                return false;
            }

            if (d.isEmpty() || !Files.isDirectory(dirPath)) {
                log.error("New Chat rejected: directory does not exist or is not a folder: '{}' (exists={}, isDir={})",
                        d, Files.exists(dirPath), Files.isDirectory(dirPath));
                tabFolder.setSelection(0);
                dirText.setFocus();
                showError.accept("The working directory does not exist or is not a folder:\n" + d);
                return false;
            }

            name = n;
            workingDirectory = Path.of(d);
            systemPrompt = promptText.getText().trim();
            initialPrompt = initialPromptText.getText().trim();
            model = modelCombo.getText();
            promptMode = modeValues[modeCombo.getSelectionIndex()];
            debug = debugCheck.getSelection();
            allowedTools = toolsSelector.getSelected();
            channelEnabled = channelCheck.getSelection();
            return true;
        };

        Button hrButton = new Button(buttonBar, SWT.PUSH);
        hrButton.setText("HR Session");
        hrButton.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        hrButton.addListener(SWT.Selection, e -> {
            if (capture.getAsBoolean()) {
                sessionKind = SessionKind.HR;
                ok = true;
                shell.dispose();
            }
        });

        Button ccButton = new Button(buttonBar, SWT.PUSH);
        ccButton.setText("CC UI Session");
        ccButton.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        ccButton.addListener(SWT.Selection, e -> {
            if (capture.getAsBoolean()) {
                sessionKind = SessionKind.CC_UI;
                ok = true;
                shell.dispose();
            }
        });

        Button cancelButton = new Button(buttonBar, SWT.PUSH);
        cancelButton.setText("Cancel");
        cancelButton.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        cancelButton.addListener(SWT.Selection, e -> {
            ok = false;
            shell.dispose();
        });

        shell.setDefaultButton(hrButton);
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

    /** How the custom system prompt is applied: none / append / replace. */
    public SystemPromptMode getSystemPromptMode() {
        return promptMode;
    }

    /** True if the session should pass the CLI's --debug flag. */
    public boolean isDebug() {
        return debug;
    }

    /** The allowed Claude Code built-in tools chosen on the Tools tab. */
    public List<String> getAllowedTools() {
        return allowedTools;
    }

    /** Whether the app-to-CC channel was enabled on the Tools tab (CC UI sessions). */
    public boolean getChannelEnabled() {
        return channelEnabled;
    }

    /** Which runner the user chose ("HR Session" vs "CC UI Session" button). */
    public SessionKind getSessionKind() {
        return sessionKind;
    }

    private static String shortDirName(String path) {
        if (path == null || path.isEmpty()) return "";
        return Path.of(path).getFileName().toString();
    }
}
