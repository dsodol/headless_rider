package com.sodol.japp.subapps.headless_rider;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;

import java.util.ArrayList;
import java.util.List;

/**
 * Reusable checkbox group over {@link CcBuiltinTools#ALL}. Constructed with an initial
 * selection; {@link #getSelected()} returns the checked tool names in canonical order.
 *
 * <p>Shared by the New Chat dialog's Tools tab and the Properties "Edit Tools" dialog — a
 * self-contained component (is-a {@link Composite}, so it extends rather than wraps).</p>
 */
final class BuiltinToolsSelector extends Composite {

    private final List<Button> checks = new ArrayList<>();

    BuiltinToolsSelector(Composite parent, int style, List<String> initialSelection) {
        super(parent, style);
        setLayout(new GridLayout(2, true));
        List<String> initial = CcBuiltinTools.sanitize(initialSelection);
        for (String name : CcBuiltinTools.ALL) {
            Button b = new Button(this, SWT.CHECK);
            b.setText(name);
            b.setSelection(initial.contains(name));
            b.setData(name);
            checks.add(b);
        }
    }

    /** Checked tool names, in {@link CcBuiltinTools#ALL} order. */
    List<String> getSelected() {
        List<String> out = new ArrayList<>();
        for (Button b : checks) {
            if (!b.isDisposed() && b.getSelection()) out.add((String) b.getData());
        }
        return out;
    }
}
