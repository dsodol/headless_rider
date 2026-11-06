package com.sodol.japp.subapps.headless_rider;

import com.sodol.japp.core.swt.DS_SashForm;
import com.sodol.japp.shared.FastTrackPanel;
import com.sodol.japp.shared.TrackedFilesPanel;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Composite;

/**
 * The Transcript tab's content: the transcript, with the chat's fast track list under it.
 * The transcript's "Fast track" checkbox shows or hides the list; the divider sets its height.
 *
 * <p>Two steps because the transcript (a WebView2) must be created with this split as its
 * parent, while the fast track list needs the tracked files panel, which frames build after it:
 * create the split, create the transcript in it, create the tracked files panel, then attach.
 */
public class FastTrackSplit extends DS_SashForm {
    private TranscriptView transcript;
    private FastTrackPanel panel;
    private FastTrackCfg cfg;
    private Runnable onChanged;

    public FastTrackSplit(Composite parent) {
        super(parent, SWT.VERTICAL);
    }

    /**
     * Build the list and the checkbox. The split edits cfg directly and calls onChanged after the
     * checkbox flips, for frames that save their settings on change.
     */
    public void attach(TranscriptView transcript, TrackedFilesPanel tracked, FastTrackCfg cfg, Runnable onChanged) {
        this.transcript = transcript;
        this.cfg = cfg;
        this.onChanged = onChanged;
        panel = new FastTrackPanel(this, tracked);
        setWeights(Math.max(1, cfg.transcriptWeight), Math.max(1, cfg.fastTrackWeight));
        setMaximizedControl(cfg.shown ? null : transcript);
        transcript.addBarCheck("Fast track", "Show a list of chosen tracked files above the input",
                cfg.shown, this::show);
    }

    private void show(boolean shown) {
        if (!shown) captureWeights();
        cfg.shown = shown;
        setMaximizedControl(shown ? null : transcript);
        if (shown) {
            setWeights(Math.max(1, cfg.transcriptWeight), Math.max(1, cfg.fastTrackWeight));
            panel.refresh();
        }
        onChanged.run();
    }

    /**
     * Copy the dragged height into cfg, for frames to call before saving. Only while the list
     * shows: a hidden list's weights are not the ones the user set.
     */
    public void captureWeights() {
        if (isDisposed() || cfg == null || getMaximizedControl() != null) return;
        int[] weights = getWeights();
        cfg.transcriptWeight = weights[0];
        cfg.fastTrackWeight = weights[1];
    }

    /** Reload the list, e.g. when the frame becomes visible. */
    public void refresh() {
        if (panel != null) panel.refresh();
    }
}
