package com.sodol.japp.subapps.headless_rider;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Dialog for creating a new chat. Captures chat name and working directory.
 */
public class NewChatDialog {

    private final Shell parentShell;
    private final Path defaultDirectory;

    private String name;
    private Path workingDirectory;
    private boolean ok;

    public NewChatDialog(Shell parentShell, Path defaultDirectory) {
        this.parentShell = parentShell;
        this.defaultDirectory = defaultDirectory;
    }

    /**
     * Opens the dialog. Returns true if user clicked OK, false if cancelled.
     */
    public boolean open() {
        Shell shell = new Shell(parentShell, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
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
        shell.setMinimumSize(400, shell.getSize().y);
        shell.setSize(400, shell.getSize().y);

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

    private static String shortDirName(String path) {
        if (path == null || path.isEmpty()) return "";
        return Path.of(path).getFileName().toString();
    }
}
