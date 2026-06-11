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
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;

import java.util.Set;

public class PromptEditDialog extends Dialog {

    public record Result(String name, String text) {}

    private final Set<String> existingNames;
    private final String noun;

    /** @param noun singular dialog-title label, e.g. "System Prompt" or "Initial Prompt" */
    public PromptEditDialog(Shell parent, Set<String> existingNames, String noun) {
        super(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
        this.existingNames = existingNames;
        this.noun = noun;
    }

    public Result openForAdd() {
        return open("Add " + noun, "", "", null);
    }

    public Result openForEdit(String currentName, String currentText) {
        return open("Edit " + noun, currentName, currentText, currentName);
    }

    private Result open(String dialogTitle, String initialName, String initialText, String selfName) {
        Shell parent = getParent();
        Shell shell = new Shell(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        shell.setText(dialogTitle);
        shell.setLayout(new GridLayout(2, false));

        Label nameLabel = new Label(shell, SWT.NONE);
        nameLabel.setText("Name:");
        nameLabel.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));

        Text nameText = new Text(shell, SWT.BORDER);
        nameText.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        nameText.setText(initialName);

        Label textLabel = new Label(shell, SWT.NONE);
        textLabel.setText("Prompt:");
        textLabel.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, false, false));

        Text bodyText = new Text(shell, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL | SWT.H_SCROLL | SWT.WRAP);
        GridData bodyData = new GridData(SWT.FILL, SWT.FILL, true, true);
        bodyData.heightHint = 280;
        bodyData.widthHint = 520;
        bodyText.setLayoutData(bodyData);
        bodyText.setText(initialText);

        Label statusLabel = new Label(shell, SWT.NONE);
        GridData statusData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        statusData.horizontalSpan = 2;
        statusLabel.setLayoutData(statusData);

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

        Result[] resultHolder = new Result[1];

        Runnable validate = () -> {
            String n = nameText.getText().trim();
            String t = bodyText.getText();
            if (n.isEmpty()) {
                statusLabel.setText("Name required.");
                okButton.setEnabled(false);
                return;
            }
            if (t.trim().isEmpty()) {
                statusLabel.setText("Prompt body required.");
                okButton.setEnabled(false);
                return;
            }
            if (!n.equals(selfName) && existingNames.contains(n)) {
                statusLabel.setText("Name '" + n + "' already exists.");
                okButton.setEnabled(false);
                return;
            }
            statusLabel.setText("");
            okButton.setEnabled(true);
        };

        nameText.addModifyListener(e -> validate.run());
        bodyText.addModifyListener(e -> validate.run());
        validate.run();

        okButton.addListener(SWT.Selection, e -> {
            resultHolder[0] = new Result(nameText.getText().trim(), bodyText.getText());
            shell.close();
        });
        cancelButton.addListener(SWT.Selection, e -> {
            resultHolder[0] = null;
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
        return resultHolder[0];
    }
}
