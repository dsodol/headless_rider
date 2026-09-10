package com.sodol.japp.subapps.headless_rider;

import com.sodol.japp.core.App;
import com.sodol.japp.core.Global_UI_Utils;
import com.sodol.japp.shared.ChatInputArea;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.SashForm;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Dialog;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Text;

import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Browser for the input-draft backups written by {@link InputBackupStore}: every backup
 * from every chat frame, newest first, with a full-text preview of the selected one.
 * Opened from the input area's "Message history" button.
 *
 * <p>{@link #open()} returns the chosen text and whether it should replace the input or
 * be inserted at the caret; {@code null} when closed without choosing. Frames normally use
 * {@link #openAndApply(Shell, App, ChatInputArea)}, which does both steps.</p>
 */
public class InputBackupDialog extends Dialog {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int PREVIEW_CHARS = 80;

    /** {@code replace}: swap the whole input for {@code text}; otherwise insert at the caret. */
    public record Result(String text, boolean replace) {}

    private final App app;
    private List<InputBackupStore.Entry> entries;
    private Table table;
    private Text preview;
    private Result result;

    public InputBackupDialog(Shell parent, App app) {
        super(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        this.app = app;
    }

    /** Open the dialog and apply the choice to {@code inputArea}; no-op when cancelled. */
    public static void openAndApply(Shell parent, App app, ChatInputArea inputArea) {
        Result r = new InputBackupDialog(parent, app).open();
        if (r == null || inputArea == null || inputArea.isDisposed()) return;
        if (r.replace()) {
            inputArea.setText(r.text());
        } else {
            inputArea.insertAtCaret(r.text());
        }
        inputArea.getInputText().setFocus();
    }

    public Result open() {
        Shell parent = getParent();
        Shell shell = new Shell(parent, getStyle());
        shell.setText("Message History");
        shell.setLayout(new GridLayout(1, false));

        entries = InputBackupStore.list(app);

        Label hint = new Label(shell, SWT.NONE);
        hint.setText(entries.isEmpty()
                ? "No input backups yet. Drafts are saved while you type and on every send."
                : entries.size() + " backup(s), newest first. Double-click inserts at the caret.");
        hint.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        SashForm sash = new SashForm(shell, SWT.HORIZONTAL);
        sash.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        table = new Table(sash, SWT.BORDER | SWT.SINGLE | SWT.FULL_SELECTION | SWT.V_SCROLL);
        table.setHeaderVisible(true);
        table.setLinesVisible(true);
        addColumn("Time", 150);
        addColumn("Frame", 80);
        addColumn("Text", 320);
        for (InputBackupStore.Entry e : entries) {
            TableItem item = new TableItem(table, SWT.NONE);
            item.setText(0, e.time().format(TIME_FORMAT));
            item.setText(1, e.kind().label + " #" + e.frameNumber());
            item.setText(2, truncate(e.firstLine()));
        }

        preview = new Text(sash, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY | SWT.WRAP | SWT.V_SCROLL);
        Font editorFont = Global_UI_Utils.createFont(app.getDefaultEditorFontDataCfg().toFontData());
        preview.setFont(editorFont);
        shell.addDisposeListener(e -> {
            if (editorFont != null && !editorFont.isDisposed()) editorFont.dispose();
        });

        sash.setWeights(new int[]{2, 3});

        Composite buttons = new Composite(shell, SWT.NONE);
        buttons.setLayout(new GridLayout(3, false));
        buttons.setLayoutData(new GridData(SWT.RIGHT, SWT.BOTTOM, false, false));

        Button insertButton = pushButton(buttons, "Insert at caret");
        Button replaceButton = pushButton(buttons, "Replace input");
        Button closeButton = pushButton(buttons, "Close");
        insertButton.setEnabled(false);
        replaceButton.setEnabled(false);

        insertButton.addListener(SWT.Selection, e -> choose(shell, false));
        replaceButton.addListener(SWT.Selection, e -> choose(shell, true));
        closeButton.addListener(SWT.Selection, e -> shell.close());
        shell.setDefaultButton(insertButton);

        table.addListener(SWT.Selection, e -> {
            InputBackupStore.Entry sel = selected();
            preview.setText(sel != null ? sel.text() : "");
            insertButton.setEnabled(sel != null);
            replaceButton.setEnabled(sel != null);
        });
        table.addListener(SWT.DefaultSelection, e -> choose(shell, false));

        if (!entries.isEmpty()) {
            table.setSelection(0);
            table.notifyListeners(SWT.Selection, null);
        }

        // 70% of the parent, centred on it.
        Rectangle pb = parent.getBounds();
        int w = Math.max(700, pb.width * 7 / 10);
        int h = Math.max(450, pb.height * 7 / 10);
        shell.setSize(w, h);
        shell.setLocation(pb.x + (pb.width - w) / 2, pb.y + (pb.height - h) / 2);

        shell.open();
        Display display = parent.getDisplay();
        while (!shell.isDisposed()) {
            if (!display.readAndDispatch()) display.sleep();
        }
        return result;
    }

    private void choose(Shell shell, boolean replace) {
        InputBackupStore.Entry sel = selected();
        if (sel == null) return;
        result = new Result(sel.text(), replace);
        shell.close();
    }

    private InputBackupStore.Entry selected() {
        int idx = table.getSelectionIndex();
        return idx >= 0 && idx < entries.size() ? entries.get(idx) : null;
    }

    private void addColumn(String title, int width) {
        TableColumn col = new TableColumn(table, SWT.LEFT);
        col.setText(title);
        col.setWidth(width);
    }

    private static Button pushButton(Composite parent, String text) {
        Button b = new Button(parent, SWT.PUSH);
        b.setText(text);
        GridData gd = new GridData(SWT.FILL, SWT.CENTER, false, false);
        gd.widthHint = 110;
        b.setLayoutData(gd);
        return b;
    }

    private static String truncate(String s) {
        return s.length() > PREVIEW_CHARS ? s.substring(0, PREVIEW_CHARS) + "..." : s;
    }
}
