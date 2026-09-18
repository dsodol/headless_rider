package com.sodol.japp.subapps.codex_ui;

import com.sodol.japp.core.App;
import com.sodol.japp.subapps.headless_rider.TranscriptView;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;

/**
 * Content of the "Codex participant" tab in a Claude Code session frame. Holds the attach/detach
 * control, a status line, an ask box, and a {@link TranscriptView} of the observer's own activity.
 *
 * <p>The {@link CodexParticipant} is constructed up front (so the view can bind to its transcript)
 * but stays idle until the user presses Attach. Everything here is defensive: the participant's
 * methods are thread-safe and non-throwing, and its status callbacks are marshalled onto the UI
 * thread with disposed-guards, so the observer can never wedge or crash the host frame.</p>
 */
public class CodexParticipantPanel extends Composite {

    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private final CodexParticipant participant;
    private final TranscriptView transcriptView;

    private final Button attachButton;
    private final Label statusLabel;
    private final Text askText;
    private final Button askButton;

    public CodexParticipantPanel(Composite parent, App app, String ccLabel, Path ccWorkingDir,
                                 TranscriptView.Source ccSource, Path transcriptFile) {
        this(parent, app, ccLabel, ccWorkingDir, ccSource, transcriptFile, null);
    }

    public CodexParticipantPanel(Composite parent, App app, String ccLabel, Path ccWorkingDir,
                                 TranscriptView.Source ccSource, Path transcriptFile,
                                 Supplier<java.util.Map<String, String>> environment) {
        super(parent, SWT.NONE);

        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        layout.verticalSpacing = 2;
        setLayout(layout);

        // ---- control row: Attach/Detach + status ------------------------------------
        Composite controlRow = new Composite(this, SWT.NONE);
        controlRow.setLayout(new GridLayout(2, false));
        controlRow.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        attachButton = new Button(controlRow, SWT.PUSH);
        attachButton.setText("Attach");
        attachButton.setToolTipText("Start a Codex observer that silently follows this session");

        statusLabel = new Label(controlRow, SWT.NONE);
        statusLabel.setText("Idle — not attached");
        statusLabel.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        // ---- ask row ----------------------------------------------------------------
        Composite askRow = new Composite(this, SWT.NONE);
        askRow.setLayout(new GridLayout(2, false));
        askRow.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        askText = new Text(askRow, SWT.BORDER | SWT.SINGLE);
        askText.setMessage("Ask Codex for an opinion… (blank = general opinion)");
        askText.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        askButton = new Button(askRow, SWT.PUSH);
        askButton.setText("Ask Codex");
        askButton.setEnabled(false);

        // ---- observer transcript ----------------------------------------------------
        // Construct the participant first so the view can bind to its transcript source.
        this.participant = new CodexParticipant(ccLabel, ccWorkingDir, ccSource, transcriptFile,
                this::onStatus, environment);

        transcriptView = new TranscriptView(this, app, participant.transcriptSource(),
                "Codex:", true, null);
        transcriptView.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        // ---- wiring -----------------------------------------------------------------
        attachButton.addListener(SWT.Selection, e -> onAttachToggle());
        askButton.addListener(SWT.Selection, e -> onAsk());
        askText.addListener(SWT.DefaultSelection, e -> onAsk()); // Enter in the box

        addDisposeListener(e -> {
            try { participant.detach(); } catch (RuntimeException ex) {
                log.debug("participant detach on dispose failed: {}", ex.toString());
            }
        });

        refreshControls();
    }

    // ---- called by the owning frame ------------------------------------------------

    public void setTrackedFiles(Supplier<List<Path>> trackedFiles) {
        transcriptView.setTrackedFiles(trackedFiles);
    }

    /** Snap the transcript to the bottom the first time the tab is shown. */
    public void onRevealed() {
        transcriptView.onRevealed();
    }

    /** Rebuild the transcript rendering after a font/config change. */
    public void onAppConfigChanged() {
        transcriptView.onAppConfigChanged();
    }

    /** Stop the observer and its polling. Call from the frame's close handler. */
    public void stop() {
        try { participant.detach(); } catch (RuntimeException ex) {
            log.debug("participant detach on stop failed: {}", ex.toString());
        }
        transcriptView.stopPolling();
    }

    // ---- handlers ------------------------------------------------------------------

    private void onAttachToggle() {
        if (participant.isAttached()) {
            participant.detach();
        } else {
            participant.attach();
        }
        refreshControls();
    }

    private void onAsk() {
        if (!participant.isAttached()) return;
        String q = askText.getText();
        participant.ask(q);
        askText.setText("");
    }

    private void onStatus(String status) {
        if (isDisposed()) return;
        getDisplay().asyncExec(() -> {
            if (isDisposed() || statusLabel.isDisposed()) return;
            statusLabel.setText(status == null ? "" : status);
            refreshControls();
        });
    }

    private void refreshControls() {
        if (isDisposed() || attachButton.isDisposed()) return;
        boolean attached = participant.isAttached();
        attachButton.setText(attached ? "Detach" : "Attach");
        askButton.setEnabled(attached);
        askText.setEnabled(attached);
    }
}
