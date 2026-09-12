package com.sodol.japp.subapps.elog_editor;

import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;

/** Read-only source snapshot with its own find bar, like the TMC source pane. */
final class ElogSourcePane extends Composite {
    private final StyledText sourceText;
    private final Composite findBar;
    private final Text query;
    private final Label findStatus;
    private Font sourceFont;

    ElogSourcePane(Composite parent, ElogEditorFrame frame) {
        super(parent, SWT.NONE);
        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        layout.verticalSpacing = 0;
        setLayout(layout);

        findBar = new Composite(this, SWT.NONE);
        GridData findData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        findData.exclude = true;
        findBar.setLayoutData(findData);
        findBar.setVisible(false);
        findBar.setLayout(new GridLayout(5, false));
        new Label(findBar, SWT.NONE).setText("Find:");
        query = new Text(findBar, SWT.BORDER);
        query.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        button("Next", "Find next (Enter / F3)", this::findNext);
        button("Prev", "Find previous (Shift+Enter / Shift+F3)", this::findPrevious);
        button("Close", "Close source find (Escape)", this::closeFind);
        findStatus = new Label(findBar, SWT.NONE);
        findStatus.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 5, 1));

        sourceText = new StyledText(this,
                SWT.MULTI | SWT.V_SCROLL | SWT.H_SCROLL | SWT.BORDER | SWT.READ_ONLY);
        sourceText.setWordWrap(false);
        sourceText.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        sourceText.setToolTipText("Source snapshot. Use Refresh Source to update.");
        sourceFont = new Font(getDisplay(), frame.getOwnerSubapp().editorFont.toFontData());
        sourceText.setFont(sourceFont);
        sourceText.addListener(SWT.KeyDown, this::keyPressed);
        sourceText.addListener(SWT.FocusIn, frame::focusChanged);
        query.addListener(SWT.KeyDown, this::keyPressed);
        query.addListener(SWT.FocusIn, frame::focusChanged);
        addListener(SWT.Dispose, this::disposeFont);
    }

    private void button(String text, String tooltip, Listener listener) {
        Button button = new Button(findBar, SWT.PUSH);
        button.setText(text);
        button.setToolTipText(tooltip);
        button.addListener(SWT.Selection, listener);
    }

    void showSource(String text, int caret) {
        sourceText.setText(text);
        sourceText.setSelection(Math.max(0, Math.min(caret, sourceText.getCharCount())));
        sourceText.showSelection();
        findStatus.setText("");
    }

    void updateFont(FontData data) {
        if (sourceFont.getFontData()[0].equals(data)) return;
        Font previous = sourceFont;
        sourceFont = new Font(getDisplay(), data);
        sourceText.setFont(sourceFont);
        previous.dispose();
    }

    boolean isTextFocused() { return sourceText.isFocusControl(); }

    void copy() { sourceText.copy(); }

    void selectAll() { sourceText.selectAll(); }

    void showFindBar() {
        ((GridData) findBar.getLayoutData()).exclude = false;
        findBar.setVisible(true);
        layout(true, true);
        String selected = sourceText.getSelectionText();
        if (!selected.isEmpty() && selected.indexOf('\n') < 0) query.setText(selected);
        query.setFocus();
        query.selectAll();
    }

    void hideFindBar() {
        ((GridData) findBar.getLayoutData()).exclude = true;
        findBar.setVisible(false);
        layout(true, true);
        sourceText.setFocus();
    }

    private void closeFind(Event event) { hideFindBar(); }

    private void keyPressed(Event event) {
        if ((event.stateMask & SWT.MOD1) != 0 && event.keyCode == 'f') {
            showFindBar();
            event.doit = false;
        } else if (event.keyCode == SWT.ESC && findBar.getVisible()) {
            hideFindBar();
            event.doit = false;
        } else if (event.keyCode == SWT.F3 || (event.widget == query
                && (event.keyCode == SWT.CR || event.keyCode == SWT.KEYPAD_CR))) {
            find((event.stateMask & SWT.SHIFT) != 0);
            event.doit = false;
        }
    }

    private void findNext(Event event) { find(false); }

    private void findPrevious(Event event) { find(true); }

    private void find(boolean backwards) {
        String term = query.getText();
        if (term.isEmpty()) {
            findStatus.setText("");
            showFindBar();
            return;
        }
        String text = sourceText.getText();
        Point selection = sourceText.getSelection();
        int from = backwards ? selection.x - 1 : selection.y;
        int match = findMatch(text, term, from, backwards);
        if (match < 0) {
            match = findMatch(text, term, backwards ? text.length() : 0, backwards);
        }
        findStatus.setText(match < 0 ? "Not found" : "");
        if (match >= 0) {
            sourceText.setSelection(match, match + term.length());
            sourceText.showSelection();
        }
    }

    /** Compare at original UTF-16 offsets; changing case can change a string's length. */
    private static int findMatch(String text, String term, int from, boolean backwards) {
        int last = text.length() - term.length();
        if (backwards) {
            for (int index = Math.min(from, last); index >= 0; index--) {
                if (text.regionMatches(true, index, term, 0, term.length())) return index;
            }
        } else {
            for (int index = Math.max(0, from); index <= last; index++) {
                if (text.regionMatches(true, index, term, 0, term.length())) return index;
            }
        }
        return -1;
    }

    private void disposeFont(Event event) { sourceFont.dispose(); }

    @Override
    protected void checkSubclass() {}
}
