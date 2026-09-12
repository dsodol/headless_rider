package com.sodol.japp.subapps.elog_editor;

import org.eclipse.swt.SWT;
import org.eclipse.swt.events.ModifyEvent;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;

/** Literal find/replace bar. The search itself runs in the browser through ElogEditorFrame. */
final class ElogFindBar extends Composite {
    private final ElogEditorFrame frame;
    private final Text query;
    private final Text replacement;
    private final Button matchCase;
    private final Composite replaceRow;
    private final Label result;
    private int anchor;

    ElogFindBar(ElogEditorFrame frame, Composite parent) {
        super(parent, SWT.NONE);
        this.frame = frame;
        setLayout(new GridLayout(1, false));
        GridData data = new GridData(SWT.FILL, SWT.CENTER, true, false);
        data.exclude = true;
        setLayoutData(data);
        setVisible(false);

        Composite row = new Composite(this, SWT.NONE);
        row.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        row.setLayout(new GridLayout(6, false));
        new Label(row, SWT.NONE).setText("Find");
        query = new Text(row, SWT.BORDER);
        query.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        matchCase = new Button(row, SWT.CHECK);
        matchCase.setText("Match case");
        matchCase.setSelection(frame.getOwnerSubapp().matchCaseSearch);
        matchCase.addListener(SWT.Selection, this::caseChanged);
        button(row, "Previous", event -> find(true));
        button(row, "Next", event -> find(false));
        button(row, "Close", this::close);

        replaceRow = new Composite(this, SWT.NONE);
        replaceRow.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        replaceRow.setLayout(new GridLayout(4, false));
        new Label(replaceRow, SWT.NONE).setText("Replace");
        replacement = new Text(replaceRow, SWT.BORDER);
        replacement.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        button(replaceRow, "Replace", this::replaceOne);
        button(replaceRow, "Replace all", this::replaceAll);
        result = new Label(this, SWT.NONE);
        result.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        query.addModifyListener(this::queryChanged);
        query.addListener(SWT.KeyDown, this::keyPressed);
        replacement.addListener(SWT.KeyDown, this::keyPressed);
        query.addListener(SWT.FocusIn, frame::focusChanged);
        replacement.addListener(SWT.FocusIn, frame::focusChanged);
    }

    private void button(Composite parent, String label, Listener listener) {
        Button button = new Button(parent, SWT.PUSH);
        button.setText(label);
        button.addListener(SWT.Selection, listener);
    }

    void setEditingEnabled(boolean enabled) { replaceRow.setEnabled(enabled); }

    void show(boolean replace) {
        replace = replace && frame.isUserEditable();
        anchor = frame.selectionStart();
        String selection = frame.selectionText();
        if (!selection.isEmpty() && selection.indexOf('\n') < 0) query.setText(selection);
        ((GridData) getLayoutData()).exclude = false;
        setVisible(true);
        ((GridData) replaceRow.getLayoutData()).exclude = !replace;
        replaceRow.setVisible(replace);
        frame.layout(true, true);
        query.setFocus();
        query.selectAll();
        search(false, true);
    }

    private void close(Event event) {
        ((GridData) getLayoutData()).exclude = true;
        setVisible(false);
        frame.layout(true, true);
        frame.focusEditor();
    }

    private void keyPressed(Event event) {
        if (event.keyCode == SWT.ESC) {
            event.doit = false;
            close(event);
        } else if (event.keyCode == SWT.CR || event.keyCode == SWT.KEYPAD_CR) {
            event.doit = false;
            find((event.stateMask & SWT.SHIFT) != 0);
        } else if ((event.stateMask & SWT.CTRL) != 0 && event.keyCode == 'f') {
            event.doit = false;
            query.setFocus();
            query.selectAll();
        } else if ((event.stateMask & SWT.CTRL) != 0 && event.keyCode == 'r') {
            event.doit = false;
            show(true);
        }
    }

    private void queryChanged(ModifyEvent event) { search(false, true); }

    private void caseChanged(Event event) {
        frame.getOwnerSubapp().matchCaseSearch = matchCase.getSelection();
        frame.getOwnerSubapp().saveSubapp();
        search(false, true);
    }

    void find(boolean backwards) {
        if (query.getText().isEmpty()) {
            show(false);
            return;
        }
        search(backwards, false);
    }

    private void search(boolean backwards, boolean fromAnchor) {
        if (query.getText().isEmpty()) {
            result.setText("");
            return;
        }
        frame.find(query.getText(), matchCase.getSelection(), backwards, fromAnchor, anchor, this::showResult);
    }

    private void showResult(ElogEditorFrame.FindResult found) {
        if (result.isDisposed()) return;
        result.setText(!found.found() ? "No match" : found.wrapped() ? "Search wrapped" : "");
    }

    private void replaceOne(Event event) {
        if (!frame.isUserEditable() || query.getText().isEmpty()) return;
        frame.replaceOne(query.getText(), matchCase.getSelection(), replacement.getText(), this::showResult);
    }

    private void replaceAll(Event event) {
        if (!frame.isUserEditable() || query.getText().isEmpty()) return;
        frame.replaceAll(query.getText(), matchCase.getSelection(), replacement.getText(), count -> {
            if (result.isDisposed()) return;
            result.setText(count == 0 ? "No match" : "Replaced " + count + " occurrences");
        });
    }

    @Override
    protected void checkSubclass() {}
}
