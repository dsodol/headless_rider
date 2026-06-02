package com.sodol.japp.subapps.headless_rider;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;

import java.util.List;

/**
 * Small modal editor for a session's allowed built-in tools. {@link #open()} returns the new
 * selection, or {@code null} if cancelled. Reuses {@link BuiltinToolsSelector} for the checkboxes.
 */
final class BuiltinToolsDialog {

    private final Shell parentShell;
    private final List<String> initialSelection;
    private List<String> result;

    BuiltinToolsDialog(Shell parentShell, List<String> initialSelection) {
        this.parentShell = parentShell;
        this.initialSelection = initialSelection;
    }

    /** Opens modally. Returns the chosen tool names, or null if cancelled. */
    List<String> open() {
        Shell shell = new Shell(parentShell, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        shell.setText("Edit Allowed Built-in Tools");
        shell.setLayout(new GridLayout(1, false));

        Label hint = new Label(shell, SWT.WRAP);
        hint.setText("Selected tools take effect after the next session resume.");
        hint.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        BuiltinToolsSelector selector = new BuiltinToolsSelector(shell, SWT.NONE, initialSelection);
        selector.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        Composite buttonBar = new Composite(shell, SWT.NONE);
        buttonBar.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, true, false));
        buttonBar.setLayout(new GridLayout(2, true));

        Button okButton = new Button(buttonBar, SWT.PUSH);
        okButton.setText("OK");
        okButton.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        okButton.addListener(SWT.Selection, e -> {
            result = selector.getSelected();
            shell.dispose();
        });

        Button cancelButton = new Button(buttonBar, SWT.PUSH);
        cancelButton.setText("Cancel");
        cancelButton.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        cancelButton.addListener(SWT.Selection, e -> {
            result = null;
            shell.dispose();
        });

        shell.setDefaultButton(okButton);
        shell.pack();
        shell.setSize(360, shell.getSize().y);

        var parentBounds = parentShell.getBounds();
        var shellSize = shell.getSize();
        shell.setLocation(
                parentBounds.x + (parentBounds.width - shellSize.x) / 2,
                parentBounds.y + (parentBounds.height - shellSize.y) / 2);

        shell.open();
        Display display = shell.getDisplay();
        while (!shell.isDisposed()) {
            if (!display.readAndDispatch()) display.sleep();
        }
        return result;
    }
}
