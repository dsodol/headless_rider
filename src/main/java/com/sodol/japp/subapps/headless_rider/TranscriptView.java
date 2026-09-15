package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.japp.core.App;
import com.sodol.japp.webview2.DS_WebView2;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.MessageBox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Read-only transcript tab shared by the interactive runner frames ({@link ClaudeCodeUiFrame},
 * and the Codex UI frame). Renders an agent's own on-disk transcript into the same WebView2
 * messages surface HeadlessRiderFrame uses (shared HTML template + JS API), and keeps it
 * current by <em>tailing</em> the append-only file: a 1s timer reads only the bytes past the
 * consumed offset and appends just the new entries, never re-navigating during normal use.
 *
 * <p>What differs per agent is only how to find the file and how to parse new bytes; that is
 * the {@link Source}. The view owns everything else: the WebView2, the button bar (Reload /
 * Show all / Collapse all / Expand all), the tail cursor and poll timer, rotation detection,
 * the "no transcript yet" note, the one-shot snap-to-bottom on first reveal, and the
 * font-change rebuild. Entries are {@link CcTranscriptReader.Entry} records regardless of
 * which agent produced them.</p>
 *
 * <p>Database and live-event clients supply an {@link IncrementalSource} instead. Its reads
 * run off SWT, return a storage cursor and stable item updates, and use the same renderer.
 *
 * <p>Polling starts automatically once the WebView2 is ready and stops when the view is
 * disposed; {@link #stopPolling()} is exposed for an early stop on frame close.</p>
 */
public class TranscriptView extends Composite {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private static final long POLL_MS = 1000;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Where the transcript lives and how to read it. One implementation per agent. */
    public interface Source {
        /** The transcript file, or null while it does not exist yet. Called on the UI thread. */
        Path locate();

        /**
         * Tail-read complete lines from {@code fromOffset}; return the entries plus the offset
         * to resume from. Must not consume a partially-written trailing line.
         */
        CcTranscriptReader.Tail parseFrom(Path file, long fromOffset, boolean showAll) throws IOException;

        /** Text shown once, while {@link #locate()} keeps returning null. */
        default String notFoundNote() {
            return "No transcript found yet.";
        }
    }

    /** Storage-neutral incremental source. All reads run on a dedicated worker, never on SWT. */
    public interface IncrementalSource {
        Batch read(long cursor, boolean showAll) throws Exception;
    }

    /** An id identifies a displayed item across deltas, final events and native-thread replay. */
    public record Update(String id, CcTranscriptReader.Entry entry) { }
    public record Batch(List<Update> updates, long cursor) { }

    private final IncrementalSource incrementalSource;
    private final ExecutorService reader;
    private boolean reading;
    private long generation;
    private String lastReadError;
    private final App app;
    private final Source source;
    private final String assistantLabel;
    private final Consumer<Boolean> onShowAllChanged;
    private final DS_WebView2 webView;

    private Supplier<List<Path>> trackedFiles = List::of;
    private List<Path> linkedPaths;
    private TrackedFileLinks fileLinks;
    private boolean pageReady;

    private boolean showAll;
    private boolean revealed;      // one-shot: snap to bottom the first time the tab is shown
    private Path file;             // cached once located (avoids re-scanning every tick)
    private long offset;           // bytes of the transcript already consumed/rendered
    private boolean polling;       // guards the self-rescheduling poll timer
    private boolean noneShown;     // "no transcript yet" note emitted once

    /**
     * @param assistantLabel   label for assistant messages, e.g. {@code "Claude:"} or {@code "Codex:"}
     * @param showAll          initial state of the "Show all" toggle (the owner persists it)
     * @param onShowAllChanged called on the UI thread when the user flips "Show all"; may be null
     */
    public TranscriptView(Composite parent, App app, Source source, String assistantLabel,
                          boolean showAll, Consumer<Boolean> onShowAllChanged) {
        this(parent, app, source, null, assistantLabel, showAll, onShowAllChanged);
    }

    public TranscriptView(Composite parent, App app, IncrementalSource source, String assistantLabel,
                          boolean showAll, Consumer<Boolean> onShowAllChanged) {
        this(parent, app, null, source, assistantLabel, showAll, onShowAllChanged);
    }

    private TranscriptView(Composite parent, App app, Source source, IncrementalSource incrementalSource,
                           String assistantLabel, boolean showAll, Consumer<Boolean> onShowAllChanged) {
        super(parent, SWT.NONE);
        this.app = app;
        this.source = source;
        this.incrementalSource = incrementalSource;
        reader = incrementalSource == null ? null : Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override public Thread newThread(Runnable work) {
                Thread thread = new Thread(work, "transcript-reader");
                thread.setDaemon(true);
                return thread;
            }
        });
        this.assistantLabel = assistantLabel;
        this.showAll = showAll;
        this.onShowAllChanged = onShowAllChanged;

        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        layout.verticalSpacing = 0;
        setLayout(layout);

        Composite bar = new Composite(this, SWT.NONE);
        bar.setLayout(new GridLayout(4, false));
        bar.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, true, false));

        Button reloadButton = new Button(bar, SWT.PUSH);
        reloadButton.setText("Reload");
        reloadButton.addListener(SWT.Selection, e -> reload());

        Button showAllButton = new Button(bar, SWT.CHECK);
        showAllButton.setText("Show all");
        showAllButton.setSelection(showAll);
        showAllButton.addListener(SWT.Selection, e -> {
            this.showAll = showAllButton.getSelection();
            if (this.onShowAllChanged != null) this.onShowAllChanged.accept(this.showAll);
            reload(); // filter change rebuilds: it alters which historical lines show
        });

        Button collapseAllButton = new Button(bar, SWT.PUSH);
        collapseAllButton.setText("Collapse all");
        collapseAllButton.addListener(SWT.Selection, e -> exec("collapseAll()"));

        Button expandAllButton = new Button(bar, SWT.PUSH);
        expandAllButton.setText("Expand all");
        expandAllButton.addListener(SWT.Selection, e -> exec("expandAll()"));

        webView = new DS_WebView2(this, SWT.NONE, null,
                app.getWorkingDirectory().resolve("data_runtime/webview2_userdata"));
        webView.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        webView.addMessageListener(this::onFileLink);
        webView.onReady(() -> {
            if (isDisposed() || webView.isDisposed()) return;
            getDisplay().asyncExec(() -> {
                reload();       // initial full populate
                startPolling(); // then tail for runtime updates
            });
        });

        addDisposeListener(new org.eclipse.swt.events.DisposeListener() {
            @Override public void widgetDisposed(org.eclipse.swt.events.DisposeEvent event) {
                polling = false;
                generation++;
                if (reader != null) reader.shutdownNow();
            }
        });
    }

    public boolean isShowAll() {
        return showAll;
    }

    /**
     * Full rebuild: re-navigate to a fresh messages page (clearing the DOM), reset the read
     * cursor, then populate from byte 0. Used only for explicit/user actions (initial load,
     * the "Show all" toggle, a font change, the Reload button), never for routine runtime
     * updates, which append incrementally via {@link #consumeNewLines()}.
     */
    public void reload() {
        if (isDisposed() || webView.isDisposed()) return;
        pageReady = false;
        generation++;
        lastReadError = null;
        linkedPaths = null;
        final long expectedGeneration = generation;
        String html = HeadlessRiderFrame.buildMessagesHtml(app).replace("</body>",
                "<script>" + TrackedFileLinks.SCRIPT + "installTrackedFileLinks();</script></body>");
        webView.navigateToString(html, () -> {
            if (isDisposed() || webView.isDisposed() || expectedGeneration != generation) return;
            file = null;
            offset = 0;
            noneShown = false;
            pageReady = true;
            refreshFileLinks();
            consumeNewLines();
        });
    }

    /**
     * The transcript is populated while its tab is hidden (zero-sized webview), so the
     * per-message sticky scroll resolves to the top. Call when the owning tab is selected:
     * the first time, snap to the bottom once the tab's resize has settled.
     */
    public void onRevealed() {
        if (isDisposed()) return;
        refreshFileLinks();
        if (revealed) return;
        revealed = true;
        getDisplay().asyncExec(() -> exec(
                "requestAnimationFrame(function(){window.scrollTo(0,document.body.scrollHeight);})"));
    }

    /** Font change needs a full rebuild (the page CSS is baked into the HTML template). */
    public void onAppConfigChanged() {
        reload();
    }

    /** Start the self-rescheduling tail timer (idempotent). */
    public void startPolling() {
        if (polling) return;
        polling = true;
        scheduleTick();
    }

    /** Stop the tail timer. Also happens automatically on dispose. */
    public void stopPolling() {
        polling = false;
    }

    private void scheduleTick() {
        if (!polling || isDisposed()) return;
        Display display = getDisplay();
        if (display == null || display.isDisposed()) return;
        display.timerExec(incrementalSource == null ? (int) POLL_MS : 250, () -> {
            if (!polling || isDisposed()) return;
            refreshFileLinks();
            consumeNewLines();
            scheduleTick();
        });
    }

    /**
     * Tail the transcript: read only the bytes appended since {@link #offset} and append the
     * resulting entries to the existing DOM (no re-navigation). The cheap idle path is a
     * single {@code Files.size()} compare. Called by the poll timer and right after a reload.
     */
    private void consumeNewLines() {
        if (isDisposed() || webView.isDisposed() || !pageReady) return;

        if (incrementalSource != null) { consumeIncremental(); return; }

        if (file == null) {
            file = source.locate();
            if (file == null) {
                if (!noneShown) {
                    noneShown = true;
                    exec("addMsg('', 'role-assistant', " + HeadlessRiderFrame.toJs(source.notFoundNote()) + ")");
                }
                return;
            }
        }

        try {
            long size = Files.size(file);
            if (size == offset) return;                   // nothing new
            if (size < offset) { reload(); return; }      // replaced/rotated

            CcTranscriptReader.Tail tail = source.parseFrom(file, offset, showAll);
            render(tail.entries());
            offset = tail.nextOffset();
        } catch (IOException e) {
            log.warn("Failed to read transcript {}", file, e);
            exec("addMsg('Error:', 'role-error', "
                    + HeadlessRiderFrame.toJs("Failed to read transcript: " + e.getMessage()) + ")");
        }
    }

    private void consumeIncremental() {
        if (reading || reader.isShutdown()) return;
        reading = true;
        final long expectedGeneration = generation;
        final long from = offset;
        final boolean all = showAll;
        final Display display = getDisplay();
        reader.submit(new Runnable() {
            @Override public void run() {
                Batch batch = null;
                Exception failure = null;
                try { batch = incrementalSource.read(from, all); }
                catch (Exception error) { failure = error; }
                final Batch result = batch;
                final Exception error = failure;
                if (display.isDisposed()) return;
                display.asyncExec(new Runnable() {
                    @Override public void run() {
                        reading = false;
                        if (isDisposed() || expectedGeneration != generation || !pageReady) return;
                        if (error != null) {
                            String message = "Failed to read transcript: " + error.getMessage();
                            if (!message.equals(lastReadError)) {
                                log.warn("Incremental transcript read failed", error);
                                exec("upsertTranscriptItem('__read_error',function(){return addMsg('Error:', 'role-error', "
                                        + HeadlessRiderFrame.toJs(message) + ");})");
                                lastReadError = message;
                            }
                            return;
                        }
                        if (lastReadError != null) {
                            exec("if(_transcriptItems.__read_error){_transcriptItems.__read_error.remove();delete _transcriptItems.__read_error;}");
                            lastReadError = null;
                        }
                        for (Update update : result.updates()) {
                            exec("upsertTranscriptItem(" + HeadlessRiderFrame.toJs(update.id())
                                    + ",function(){return " + renderScript(update.entry()) + ";})");
                        }
                        offset = result.cursor();
                    }
                });
            }
        });
    }

    /** Append a batch of entries to the WebView via the shared message JS API. */
    private void render(List<CcTranscriptReader.Entry> entries) {
        for (CcTranscriptReader.Entry entry : entries) exec(renderScript(entry));
    }

    private String renderScript(CcTranscriptReader.Entry en) {
        String ts = HeadlessRiderFrame.toJs(en.meta());
        String text = HeadlessRiderFrame.toJs(en.text());
        return switch (en.kind()) {
            case USER -> "addMsg('You:', 'role-user', " + text + ", false, " + ts + ")";
            case ASSISTANT -> "addMsgHtml(" + HeadlessRiderFrame.toJs(assistantLabel) + ", 'role-assistant', "
                    + HeadlessRiderFrame.toJs(HeadlessRiderFrame.renderMarkdown(en.text())) + ", false, " + ts + ")";
            case THINKING -> "addMsg('Thinking:', 'role-assistant', " + text + ", false, " + ts + ")";
            case TOOL_USE -> "addToolUse(" + HeadlessRiderFrame.toJs(en.toolName()) + "," + text + ","
                    + HeadlessRiderFrame.toJs(en.toolId()) + "," + ts + ")";
            case TOOL_RESULT -> "addToolResult(" + HeadlessRiderFrame.toJs(en.toolId()) + "," + text + ","
                    + en.isError() + "," + ts + ")";
            case SUMMARY -> "addMsg('Summary:', 'role-assistant', " + text + ", true, " + ts + ")";
            case SYSTEM -> en.isError()
                    ? "addMsg('Error:', 'role-error', " + text + ", false, " + ts + ")"
                    : "addMsg('System:', 'role-tool', " + text + ", true, " + ts + ")";
            case CHANNEL -> "addMsg(" + HeadlessRiderFrame.toJs("Channel (" + en.toolName() + "):")
                    + ", 'role-tool', " + text + ", false, " + ts + ")";
        };
    }

    /** The owner supplies the common panel's current chosen paths, without name transformations. */
    public void setTrackedFiles(Supplier<List<Path>> trackedFiles) {
        this.trackedFiles = trackedFiles;
        linkedPaths = null;
        refreshFileLinks();
    }

    private void refreshFileLinks() {
        if (isDisposed() || !pageReady) return;
        List<Path> paths = List.copyOf(trackedFiles.get());
        if (paths.equals(linkedPaths)) return;
        linkedPaths = paths;
        fileLinks = new TrackedFileLinks(app.getWorkingDirectory(), paths);
        exec("setTrackedFiles(" + JSON.valueToTree(fileLinks.aliases()) + ")");
    }

    private void onFileLink(String message) {
        if (isDisposed() || !pageReady) return;
        try {
            JsonNode request = JSON.readTree(message);
            if (!"tracked-file".equals(request.path("type").asText())) return;
            JsonNode lineNode = request.path("line");
            if (!lineNode.isIntegralNumber() || !lineNode.canConvertToInt() || lineNode.asInt() < 1) return;
            // Resolve again against the current selection, including edits since the link was rendered.
            refreshFileLinks();
            Path path = fileLinks == null ? null : fileLinks.resolve(request.path("name").asText());
            if (path == null) return;
            if (!Files.isRegularFile(path)) {
                fileLinkError("File not found: " + path);
            } else if (!app.getdefaultSubapp().getFileBrowserFrame().openFile(path, lineNode.asInt())) {
                fileLinkError("No registered editor opened: " + path);
            }
        } catch (IOException | RuntimeException ex) {
            log.warn("Cannot open transcript file link", ex);
            fileLinkError("Could not open file: " + ex.getMessage());
        }
    }

    private void fileLinkError(String message) {
        MessageBox dialog = new MessageBox(getShell(), SWT.ICON_WARNING | SWT.OK);
        dialog.setText("Open tracked file");
        dialog.setMessage(message);
        dialog.open();
    }

    private void exec(String script) {
        if (webView != null && !webView.isDisposed()) {
            webView.executeScript(script, null);
        }
    }
}
