package com.sodol.japp.subapps.elog_editor;

import com.sodol.headless_rider.elog.Project;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;

/** Modal dialog around {@link ElogProjectForm}, used to register a new project. */
final class ElogProjectDialog {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private final Shell dialog;
    private final ElogProjectForm form;
    private final Button ok;
    private Project result;

    /** Show the dialog and block until it closes. Returns the new project, or null when cancelled. */
    static Project open(Shell parent, ElogEditorSubapp subapp) {
        ElogProjectDialog instance = new ElogProjectDialog(parent, subapp);
        instance.run();
        return instance.result;
    }

    private ElogProjectDialog(Shell parent, ElogEditorSubapp subapp) {
        dialog = new Shell(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        dialog.setText("New Elog project");
        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 10;
        layout.marginHeight = 10;
        layout.verticalSpacing = 8;
        dialog.setLayout(layout);

        form = new ElogProjectForm(dialog, subapp, null);
        form.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        Composite row = new Composite(dialog, SWT.NONE);
        GridLayout rowLayout = ElogProjectForm.noMarginGrid(2);
        rowLayout.makeColumnsEqualWidth = true;
        row.setLayout(rowLayout);
        row.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, false, false));
        ok = ElogProjectForm.button(row, "OK", this::accept);
        ElogProjectForm.button(row, "Cancel", dialog::close);
        GridData okData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        okData.widthHint = 90;
        ok.setLayoutData(okData);
        form.setOnChanged(() -> ok.setEnabled(form.isValid()));
        ok.setEnabled(form.isValid());

        dialog.setDefaultButton(ok);
        dialog.pack();
        Point size = dialog.getSize();
        dialog.setMinimumSize(size);
        Rectangle bounds = parent.getBounds();
        dialog.setLocation(bounds.x + (bounds.width - size.x) / 2, bounds.y + (bounds.height - size.y) / 2);
    }

    private void run() {
        dialog.open();
        form.focusName();
        Display display = dialog.getDisplay();
        while (!dialog.isDisposed()) {
            if (!display.readAndDispatch()) display.sleep();
        }
    }

    private void accept() {
        if (!form.isValid()) return;
        result = form.build();
        log.debug("New Elog project accepted: {} ({} sources, syslib {})",
                result.name(), result.roots().size(), result.syslib());
        dialog.close();
    }
}
