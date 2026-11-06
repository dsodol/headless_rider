package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.japp.core.App;
import com.sodol.japp.webview2.DS_WebView2;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StackLayout;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.swt.widgets.MessageBox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicReference;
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
    private static final int RENDER_CHUNK_ITEMS = 32;
    private static final int RENDER_CHUNK_CHARS = 128 * 1024;
    private static final int RENDER_TIMEOUT_MS = 30000;
    private static final long BACKLOG_BUDGET_MS = 15000;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PAGE_DIAGNOSTICS = """
            <script>
            window.__transcriptErrors = [];
            window.addEventListener('error', function(event) {
                if (window.__transcriptErrors.length < 10)
                    window.__transcriptErrors.push({name: event.error ? event.error.name : 'Error',
                        line: event.lineno, column: event.colno});
            });
            </script>
            """;
    private final String diagnosticId = Integer.toHexString(System.identityHashCode(this));
    private boolean browserReady;
    private boolean renderFailed;
    private long lastReadLogNanos;
    private long readStartedNanos;
    private long scriptNumber;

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

        /** Shown until the source produces displayable messages. */
        default String emptyNote() { return "No messages to display yet."; }
    }

    /**
     * An id identifies a displayed item across deltas, final events and native-thread replay.
     * {@code sequence} is the stored event the item was last projected from, 0 when the source has
     * no event numbering; it is what lets a message find itself in the raw journal.
     */
    public record Update(String id, CcTranscriptReader.Entry entry, long sequence) {
        public Update(String id, CcTranscriptReader.Entry entry) { this(id, entry, 0); }
    }
    public record Batch(List<Update> updates, long cursor) { }

    private final IncrementalSource incrementalSource;
    private final ExecutorService reader;
    private boolean reading;
    private boolean rendering;
    private long generation;
    private String lastReadError;
    private final App app;
    private final Source source;
    private final String assistantLabel;
    private final boolean raw;
    private final Consumer<Boolean> onShowAllChanged;
    private final DS_WebView2 webView;
    private final Composite content;
    private final StackLayout contentLayout;
    private final Composite statusPanel;
    private final Label statusLabel;
    private final Label rawProgress;
    private final Composite bar;
    private final Set<String> renderedRawItems = new HashSet<>();
    /** Rendered raw items by the stored event they show, so a locate can land on the next one. */
    private final java.util.TreeMap<Long, String> renderedRawEvents = new java.util.TreeMap<>();
    /** Displayed item to the stored event it came from, for "Locate in raw". */
    private final Map<String, Long> sequences = new HashMap<>();
    private Consumer<Long> locateHandler;
    private java.util.function.BiConsumer<Menu, String> itemMenuExtender;
    private long pendingLocate;  // event awaited while the journal is still being read; 0 when none

    private Supplier<List<Path>> trackedFiles = List::of;
    private List<Path> linkedPaths;
    private TrackedFileLinks fileLinks;
    private boolean pageReady;

    private boolean showAll;
    private boolean revealed;      // one-shot: snap to bottom the first time the tab is shown
    private boolean backlog;       // catching up on stored history: stay hidden until it is all rendered
    private int backlogItems;      // rendered while catching up, for the status line
    private long backlogStarted;
    private Path file;             // cached once located (avoids re-scanning every tick)
    private long offset;           // bytes of the transcript already consumed/rendered
    private boolean polling;       // guards the self-rescheduling poll timer

    /**
     * @param assistantLabel   label for assistant messages, e.g. {@code "Claude:"} or {@code "Codex:"}
     * @param showAll          initial state of the "Show all" toggle (the owner persists it)
     * @param onShowAllChanged called on the UI thread when the user flips "Show all"; may be null
     */
    public TranscriptView(Composite parent, App app, Source source, String assistantLabel,
                          boolean showAll, Consumer<Boolean> onShowAllChanged) {
        this(parent, app, source, null, assistantLabel, showAll, onShowAllChanged, false);
    }

    public TranscriptView(Composite parent, App app, IncrementalSource source, String assistantLabel,
                          boolean showAll, Consumer<Boolean> onShowAllChanged) {
        this(parent, app, null, source, assistantLabel, showAll, onShowAllChanged, false);
    }

    /** Raw data uses HR's raw renderer and the same loading, error, polling and replay lifecycle. */
    public static TranscriptView raw(Composite parent, App app, IncrementalSource source,
                                     boolean pretty, Consumer<Boolean> onPrettyChanged) {
        return new TranscriptView(parent, app, null, source, "", pretty, onPrettyChanged, true);
    }

    private TranscriptView(Composite parent, App app, Source source, IncrementalSource incrementalSource,
                           String assistantLabel, boolean showAll, Consumer<Boolean> onShowAllChanged, boolean raw) {
        super(parent, SWT.NONE);
        this.app = app;
        this.raw = raw;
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
        log.debug("Transcript {}: creating view, source={}, incremental={}, showAll={}", diagnosticId,
                (incrementalSource == null ? source : incrementalSource).getClass().getName(), incrementalSource != null, showAll);

        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        layout.verticalSpacing = 0;
        setLayout(layout);

        bar = new Composite(this, SWT.NONE);
        bar.setLayout(new GridLayout(raw ? 5 : 4, false));
        bar.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        Button reloadButton = new Button(bar, SWT.PUSH);
        reloadButton.setText("Reload");
        reloadButton.addListener(SWT.Selection, e -> reload());

        Button showAllButton = new Button(bar, SWT.CHECK);
        showAllButton.setText(raw ? "Pretty JSON" : "Show all");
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

        rawProgress = raw ? new Label(bar, SWT.NONE) : null;
        if (rawProgress != null) {
            rawProgress.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, true, false));
            rawProgress.setText("0 events loaded");
        }

        content = new Composite(this, SWT.NONE);
        content.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        contentLayout = new StackLayout();
        content.setLayout(contentLayout);
        statusPanel = new Composite(content, SWT.NONE);
        statusPanel.setLayout(new GridLayout(1, false));
        statusLabel = new Label(statusPanel, SWT.WRAP | SWT.CENTER);
        statusLabel.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, true));
        showStatus("Loading transcript...");

        webView = new DS_WebView2(content, SWT.NONE, null,
                app.getWorkingDirectory().resolve("data_runtime/webview2_userdata"));
        content.layout(true, true);
        webView.addMessageListener(this::onFileLink);
        webView.onReady(new Runnable() {
            @Override public void run() {
                if (isDisposed() || webView.isDisposed()) return;
                browserReady = true;
                log.debug("Transcript {}: WebView ready, viewBounds={}, browserBounds={}",
                        diagnosticId, getBounds(), webView.getBounds());
                getDisplay().asyncExec(new Runnable() {
                    @Override public void run() {
                        if (isDisposed() || webView.isDisposed()) return;
                        reload();
                        startPolling();
                    }
                });
            }
        });
        getDisplay().timerExec(10000, new Runnable() {
            @Override public void run() {
                if (!isDisposed() && !browserReady) {
                    log.warn("Transcript {}: WebView still not ready after 10 seconds, bounds={}, visible={}",
                            diagnosticId, getBounds(), isVisible());
                    showStatus("The transcript browser is still starting...");
                }
            }
        });

        addDisposeListener(new org.eclipse.swt.events.DisposeListener() {
            @Override public void widgetDisposed(org.eclipse.swt.events.DisposeEvent event) {
                log.debug("Transcript {}: disposed, cursor={}, reading={}, pageReady={}", diagnosticId, offset, reading, pageReady);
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
        showStatus("Loading transcript...");
        if (!browserReady) return;
        pageReady = false;
        renderFailed = false;
        reading = false;
        rendering = false;
        revealed = false;
        // A paged source hands over its history a slice at a time; the Raw tab reveals each slice
        // on purpose (it counts events as they load), the chat page waits for the whole backlog.
        backlog = incrementalSource != null && !raw;
        backlogItems = 0;
        backlogStarted = System.nanoTime();
        renderedRawItems.clear();
        renderedRawEvents.clear();
        sequences.clear(); // a rebuild re-projects every item; pendingLocate survives for the retry
        if (rawProgress != null) rawProgress.setText("0 events loaded");
        generation++;
        lastReadError = null;
        linkedPaths = null;
        final long expectedGeneration = generation;
        final long navigationStarted = System.nanoTime();
        log.debug("Transcript {}: reload, generation={}, browserReady={}, showAll={}",
                diagnosticId, generation, browserReady, showAll);
        String html = (raw ? RawMessages.html(app) : HeadlessRiderFrame.buildMessagesHtml(app))
                .replace("<head>", "<head>" + PAGE_DIAGNOSTICS);
        if (!raw) html = html.replace("</body>",
                "<script>" + TrackedFileLinks.SCRIPT + "installTrackedFileLinks();</script></body>");
        log.debug("Transcript {}: navigating to HTML, generation={}, htmlLength={}", diagnosticId, generation, html.length());
        webView.navigateToString(html, new Runnable() {
            @Override public void run() {
                if (isDisposed() || webView.isDisposed() || expectedGeneration != generation) return;
                file = null;
                offset = 0;
                pageReady = true;
                lastReadLogNanos = 0;
                log.debug("Transcript {}: navigation completed, generation={}, elapsedMs={}, browserBounds={}",
                        diagnosticId, generation, (System.nanoTime() - navigationStarted) / 1_000_000, webView.getBounds());
                debugPage("navigation completed");
                refreshFileLinks();
                consumeNewLines();
            }
        });
        getDisplay().timerExec(10000, new Runnable() {
            @Override public void run() {
                if (!isDisposed() && generation == expectedGeneration && !pageReady) {
                    log.warn("Transcript {}: HTML navigation still pending after 10 seconds, generation={}, browserReady={}",
                            diagnosticId, generation, browserReady);
                    showStatus("The transcript is still loading. Use Reload to retry.");
                }
            }
        });
    }

    /**
     * The transcript is populated while its tab is hidden (zero-sized webview), so the
     * per-message sticky scroll resolves to the top. Call when the owning tab is selected:
     * the first time, snap to the bottom once the tab's resize has settled.
     */
    public void onRevealed() {
        if (isDisposed()) return;
        log.debug("Transcript {}: revealed, browserReady={}, pageReady={}, bounds={}, browserBounds={}",
                diagnosticId, browserReady, pageReady, getBounds(), webView.getBounds());
        if (pageReady) debugPage("revealed");
        refreshFileLinks();
        if (raw) consumeNewLines();
        if (!pageReady || renderFailed || revealed) return;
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
        log.debug("Transcript {}: polling started, incremental={}", diagnosticId, incrementalSource != null);
        scheduleTick();
    }

    /** Stop the tail timer. Also happens automatically on dispose. */
    public void stopPolling() {
        log.debug("Transcript {}: polling stopped at cursor {}", diagnosticId, offset);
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
        if (isDisposed() || webView.isDisposed() || !pageReady || renderFailed || rendering) return;
        if (raw && !isVisible()) return; // A hidden Raw tab must not replay an entire event journal.

        if (incrementalSource != null) { consumeIncremental(); return; }

        try {
            if (file == null) file = source.locate();
            if (file == null) {
                renderBatch(List.of(), offset, source.notFoundNote(), false);
                return;
            }
            long size = Files.size(file);
            if (size < offset) { reload(); return; }      // replaced/rotated
            if (size != offset) {
                CcTranscriptReader.Tail tail = source.parseFrom(file, offset, showAll);
                log.debug("Transcript {}: file read offset {} -> {}, entries={}", diagnosticId, offset, tail.nextOffset(), tail.entries().size());
                List<Update> updates = new ArrayList<>();
                for (int i = 0; i < tail.entries().size(); i++)
                    updates.add(new Update("file:" + offset + ":" + i, tail.entries().get(i)));
                renderBatch(updates, tail.nextOffset(), source.notFoundNote(), !updates.isEmpty());
            } else {
                renderBatch(List.of(), offset, source.notFoundNote(), false);
            }
        } catch (IOException | RuntimeException error) {
            readFailed(error);
        }
    }

    private void consumeIncremental() {
        long now = System.nanoTime();
        if (reading || reader.isShutdown()) {
            if (reading && now - readStartedNanos >= 10_000_000_000L && now - lastReadLogNanos >= 10_000_000_000L) {
                lastReadLogNanos = now;
                log.warn("Transcript {}: read still pending, cursor={}, elapsedMs={}",
                        diagnosticId, offset, (now - readStartedNanos) / 1_000_000);
            }
            return;
        }
        reading = true;
        readStartedNanos = now;
        final boolean logRead = lastReadLogNanos == 0 || now - lastReadLogNanos >= 30_000_000_000L;
        if (logRead) {
            lastReadLogNanos = now;
            log.debug("Transcript {}: reading, generation={}, cursor={}, showAll={}", diagnosticId, generation, offset, showAll);
        }
        final long expectedGeneration = generation;
        final long from = offset;
        final boolean all = showAll;
        final Display display = getDisplay();
        reader.submit(new Runnable() {
            @Override public void run() {
                Batch batch = null;
                Exception failure = null;
                try {
                    batch = incrementalSource.read(from, all);
                    if (batch == null) throw new IOException("Transcript source returned no batch.");
                }
                catch (Exception error) { failure = error; }
                final Batch result = batch;
                final Exception error = failure;
                if (display.isDisposed()) return;
                display.asyncExec(new Runnable() {
                    @Override public void run() {
                        if (isDisposed() || expectedGeneration != generation || !pageReady) {
                            log.debug("Transcript {}: discarded read, requestedGeneration={}, currentGeneration={}, pageReady={}",
                                    diagnosticId, expectedGeneration, generation, pageReady);
                            return;
                        }
                        reading = false;
                        if (renderFailed) return;
                        if (error != null) {
                            readFailed(error);
                            return;
                        }
                        // Consuming no event means the stored history is in: the page can be shown.
                        if (backlog && result.cursor() == from) backlog = false;
                        if (logRead || !result.updates().isEmpty() || result.cursor() != from)
                            log.debug("Transcript {}: read completed, generation={}, cursor={} -> {}, updates={}, elapsedMs={}, visible={}",
                                    diagnosticId, generation, from, result.cursor(), result.updates().size(),
                                    (System.nanoTime() - readStartedNanos) / 1_000_000, isVisible());
                        renderBatch(result.updates(), result.cursor(), incrementalSource.emptyNote(),
                                logRead || !result.updates().isEmpty());
                    }
                });
            }
        });
    }

    /** A storage cursor is committed only after every browser chunk acknowledges success. */
    private void renderBatch(List<Update> updates, long cursor, String emptyNote, boolean logBatch) {
        if (updates.isEmpty() && lastReadError == null && contentLayout.topControl == webView) {
            offset = cursor; // The source consumed events that do not change the display.
            return;
        }
        rendering = true;
        renderChunk(updates, 0, cursor, emptyNote, generation, logBatch);
    }

    private void renderChunk(final List<Update> updates, final int start, final long cursor,
                             final String emptyNote, final long expectedGeneration, final boolean logBatch) {
        if (isDisposed() || expectedGeneration != generation || !pageReady || renderFailed) return;
        try {
            StringBuilder script = new StringBuilder();
            if (start == 0) {
                if (!updates.isEmpty())
                    script.append("var note=document.getElementById('__transcript_empty');if(note)note.remove();");
                if (lastReadError != null)
                    script.append("if(_transcriptItems.__read_error){_transcriptItems.__read_error.remove();")
                            .append("delete _transcriptItems.__read_error;}");
            }
            int end = start;
            while (end < updates.size() && end - start < RENDER_CHUNK_ITEMS) {
                Update update = updates.get(end);
                if (update.sequence() > 0) sequences.put(update.id(), update.sequence());
                String item = "upsertTranscriptItem(" + HeadlessRiderFrame.toJs(update.id())
                        + ",function(){return " + renderScript(update.entry()) + ";});";
                // Keep a single large event intact, but do not queue more events behind it.
                if (end > start && script.length() + item.length() > RENDER_CHUNK_CHARS) break;
                script.append(item);
                end++;
            }
            final int next = end;
            final boolean last = next == updates.size();
            if (last)
                script.append("if(!document.getElementById('chat').children.length){")
                        .append("var note=addMsg('', 'role-assistant', ").append(HeadlessRiderFrame.toJs(emptyNote))
                        .append(");note.id='__transcript_empty';}");
            String javascript = script.toString();
            if (raw) javascript = "beginRawBatch();try{" + javascript + "}finally{endRawBatch();}";
            exec(javascript, raw || (last && !backlog), new Consumer<Boolean>() {
                @Override public void accept(Boolean success) {
                    if (!success) {
                        rendering = false;
                        return;
                    }
                    if (rawProgress != null && next > start) {
                        for (int i = start; i < next; i++) {
                            renderedRawItems.add(updates.get(i).id());
                            renderedRawEvents.put(updates.get(i).sequence(), updates.get(i).id());
                        }
                        rawProgress.setText(renderedRawItems.size() + " events loaded");
                        rawProgress.getParent().layout();
                        if (pendingLocate > 0 && revealFrom(pendingLocate)) pendingLocate = 0;
                    }
                    if (last) {
                        offset = cursor;
                        rendering = false;
                        lastReadError = null;
                        if (logBatch) debugPage("batch acknowledged");
                        if (backlog) continueBacklog(updates.size());
                    } else {
                        // Yield to SWT between chunks; never have two render chunks in flight.
                        getDisplay().asyncExec(new Runnable() {
                            @Override public void run() {
                                renderChunk(updates, next, cursor, emptyNote, expectedGeneration, logBatch);
                            }
                        });
                    }
                }
            });
        } catch (RuntimeException error) {
            log.warn("Transcript " + diagnosticId + ": cannot prepare render batch at cursor " + offset, error);
            failRendering();
        }
    }

    /**
     * Ask the source for the next slice of history straight away. Letting the poll timer pace the
     * catch-up would reveal the page after its first slice and then scroll it through the rest,
     * one jump per tick. If a session is being appended to faster than it can be drained, give up
     * on the quiet catch-up after {@link #BACKLOG_BUDGET_MS} and show what is rendered so far.
     */
    private void continueBacklog(int rendered) {
        backlogItems += rendered;
        if ((System.nanoTime() - backlogStarted) / 1_000_000 >= BACKLOG_BUDGET_MS) {
            log.debug("Transcript {}: catch-up budget spent after {} items, revealing at cursor {}",
                    diagnosticId, backlogItems, offset);
            backlog = false; // this slice did not reveal the page; the next poll tick will
            return;
        }
        showStatus("Loading transcript... " + backlogItems + " messages");
        getDisplay().asyncExec(new Runnable() {
            @Override public void run() { consumeNewLines(); }
        });
    }

    private void removeEmptyNote() {
        exec("var note=document.getElementById('__transcript_empty');if(note)note.remove();");
    }

    private void readFailed(Exception error) {
        String message = "Failed to read transcript: " + error.getMessage();
        if (!message.equals(lastReadError)) {
            log.warn("Transcript " + diagnosticId + ": read failed at cursor " + offset, error);
            removeEmptyNote();
            exec("upsertTranscriptItem('__read_error',function(){return addMsg('Error:', 'role-error', "
                    + HeadlessRiderFrame.toJs(message) + ");})", true);
            lastReadError = message;
        }
    }

    private void showStatus(String text) {
        statusLabel.setText(text);
        contentLayout.topControl = statusPanel;
        content.layout(true, true);
    }

    private String renderScript(CcTranscriptReader.Entry en) {
        String ts = HeadlessRiderFrame.toJs(en.meta());
        String text = HeadlessRiderFrame.toJs(en.text());
        if (raw) return "addRaw(" + text + "," + "stdin".equals(en.toolName()) + ","
                + HeadlessRiderFrame.toJs(en.toolName()) + "," + ts + "," + showAll + ","
                + (showAll ? HeadlessRiderFrame.toJs(RawMessages.format(en.text())) : "null") + ")";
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

    /**
     * Add an owner's checkbox after the built-in toolbar controls. The owner keeps the state;
     * onChanged runs on the UI thread with the new value.
     */
    public Button addBarCheck(String text, String tooltip, boolean selected, Consumer<Boolean> onChanged) {
        Button check = new Button(bar, SWT.CHECK);
        check.setText(text);
        check.setToolTipText(tooltip);
        check.setSelection(selected);
        check.addListener(SWT.Selection, e -> onChanged.accept(check.getSelection()));
        ((GridLayout) bar.getLayout()).numColumns++;
        bar.layout(true);
        return check;
    }

    /** The owner supplies the common panel's current chosen paths, without name transformations. */
    public void setTrackedFiles(Supplier<List<Path>> trackedFiles) {
        this.trackedFiles = trackedFiles;
        linkedPaths = null;
        refreshFileLinks();
    }

    private void refreshFileLinks() {
        if (raw || isDisposed() || !pageReady) return;
        List<Path> paths = List.copyOf(trackedFiles.get());
        if (paths.equals(linkedPaths)) return;
        linkedPaths = paths;
        fileLinks = new TrackedFileLinks(app.getWorkingDirectory(), paths);
        exec("setTrackedFiles(" + JSON.valueToTree(fileLinks.aliases()) + ")");
    }

    /**
     * Shows an item before its stored event is read, as a sent message is shown before the agent
     * has confirmed it. The source later projects the same id and replaces it in place. The read
     * cursor does not move, and a reload drops the item until its event is stored.
     */
    public void showNow(String id, CcTranscriptReader.Entry entry) {
        if (isDisposed() || raw || !pageReady) return;
        exec("var note=document.getElementById('__transcript_empty');if(note)note.remove();"
                + "upsertTranscriptItem(" + HeadlessRiderFrame.toJs(id) + ",function(){return " + renderScript(entry) + ";});");
    }

    /**
     * Offers "Locate in raw" on a message, reporting the stored event it was projected from. The
     * menu appears only once a handler is set, so a view without a raw counterpart keeps the
     * browser's own context menu.
     */
    public void setLocateHandler(Consumer<Long> handler) { locateHandler = handler; }

    /** Lets the owner add items to an entry's right-click menu, given the entry's display id. */
    public void setItemMenuExtender(java.util.function.BiConsumer<Menu, String> extender) { itemMenuExtender = extender; }

    /**
     * Scroll this (raw) view to the event an item came from and flash it. The journal may not have
     * been read that far yet, so an absent event is remembered and revealed as soon as it renders.
     */
    public void locate(long sequence) {
        if (isDisposed() || !raw || sequence <= 0) return;
        if (revealFrom(sequence)) return;
        pendingLocate = sequence;
        consumeNewLines();
    }

    /**
     * Reveals the first rendered event at or after the sequence. A raw view can leave events out
     * (UCAI's own notes are not messages), so an item projected from one of those lands on the
     * message that follows it. Events render in order, so a later one means the target is not coming.
     */
    private boolean revealFrom(long sequence) {
        java.util.Map.Entry<Long, String> next = renderedRawEvents.ceilingEntry(sequence);
        if (next == null) return false;
        revealItem(next.getValue());
        return true;
    }

    private void revealItem(String id) {
        exec("var el=_transcriptItems[" + HeadlessRiderFrame.toJs(id) + "];if(el){"
                + "el.scrollIntoView({block:'center'});"
                + "var previous=el.style.backgroundColor;el.style.backgroundColor='#fff3b0';"
                + "setTimeout(function(){el.style.backgroundColor=previous;},1500);}");
    }

    /**
     * The page cancels the browser's menu on a transcript item, so this menu has to offer Copy.
     * The selection is read by the page at right-click time and passed in.
     */
    private void showItemMenu(String itemId, final String selection) {
        final Menu menu = new Menu(getShell(), SWT.POP_UP);
        MenuItem copy = new MenuItem(menu, SWT.PUSH);
        copy.setText("Copy");
        copy.setEnabled(!selection.isEmpty());
        copy.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { copyToClipboard(selection); }
        });
        if (itemMenuExtender != null) {
            int before = menu.getItemCount();
            MenuItem separator = new MenuItem(menu, SWT.SEPARATOR);
            itemMenuExtender.accept(menu, itemId);
            if (menu.getItemCount() == before + 1) separator.dispose(); // the owner added nothing for this item
        }
        Long event = sequences.get(itemId);
        if (locateHandler != null && event != null && event > 0) {
            final long sequence = event;
            new MenuItem(menu, SWT.SEPARATOR);
            MenuItem locate = new MenuItem(menu, SWT.PUSH);
            locate.setText("Locate in raw");
            locate.addListener(SWT.Selection, new Listener() {
                @Override public void handleEvent(Event selected) { locateHandler.accept(sequence); }
            });
        }
        menu.addListener(SWT.Hide, new Listener() {
            @Override public void handleEvent(Event hidden) {
                getDisplay().asyncExec(new Runnable() {
                    @Override public void run() { if (!menu.isDisposed()) menu.dispose(); }
                });
            }
        });
        menu.setLocation(getDisplay().getCursorLocation());
        menu.setVisible(true);
    }

    private void copyToClipboard(String text) {
        org.eclipse.swt.dnd.Clipboard clipboard = new org.eclipse.swt.dnd.Clipboard(getDisplay());
        try {
            clipboard.setContents(new Object[] { text },
                    new org.eclipse.swt.dnd.Transfer[] { org.eclipse.swt.dnd.TextTransfer.getInstance() });
        } finally {
            clipboard.dispose();
        }
    }

    private void onFileLink(String message) {
        if (isDisposed() || !pageReady) return;
        try {
            if (raw && RawMessages.copyMessage(message)) return;
            JsonNode request = JSON.readTree(message);
            if ("item-menu".equals(request.path("type").asText())) {
                showItemMenu(request.path("id").asText(), request.path("selection").asText(""));
                return;
            }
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

    /** Structural browser diagnostics only: never reads message text, HTML, or script arguments. */
    private void debugPage(final String phase) {
        if (!log.isDebugEnabled() || isDisposed() || webView.isDisposed()) return;
        final long expectedGeneration = generation;
        webView.executeScript("""
                (function() {
                    var chat = document.getElementById('chat');
                    return {readyState: document.readyState, chatFound: !!chat,
                        children: chat ? chat.children.length : 0,
                        messages: document.querySelectorAll('.msg').length,
                        items: typeof _transcriptItems === 'object' ? Object.keys(_transcriptItems).length : -1,
                        viewportWidth: window.innerWidth, viewportHeight: window.innerHeight,
                        addMsg: typeof addMsg, addMsgHtml: typeof addMsgHtml,
                        upsertTranscriptItem: typeof upsertTranscriptItem,
                        setTrackedFiles: typeof setTrackedFiles,
                        scriptErrors: window.__transcriptErrors || []};
                })()
                """, new Consumer<String>() {
            @Override public void accept(String result) {
                if (isDisposed() || expectedGeneration != generation) return;
                log.debug("Transcript {}: DOM {}, generation={}, cursor={}, result={}",
                        diagnosticId, phase, generation, offset, result);
            }
        });
    }

    private void failRendering() {
        renderFailed = true;
        rendering = false;
        showStatus("Unable to display the transcript. Use Reload to retry.");
    }

    private void exec(String script) { exec(script, false); }

    private void exec(String script, boolean reveal) { exec(script, reveal, null); }

    private void exec(String script, final boolean reveal, final Consumer<Boolean> onComplete) {
        if (webView == null || webView.isDisposed() || !pageReady || renderFailed) return;
        final long number = ++scriptNumber;
        final long expectedGeneration = generation;
        final int scriptLength = script.length();
        final boolean[] completed = {false};
        // WebView retains native callbacks; do not retain an acknowledged journal batch with them.
        final AtomicReference<Consumer<Boolean>> pending = new AtomicReference<>(onComplete);
        final Consumer<String> receive = new Consumer<String>() {
            @Override public void accept(String result) {
                if (completed[0]) return;
                completed[0] = true;
                Consumer<Boolean> completion = pending.getAndSet(null);
                if (isDisposed() || expectedGeneration != generation) return;
                boolean success = false;
                try {
                    JsonNode outcome = result == null ? null : JSON.readTree(result);
                    success = outcome != null && outcome.path("ok").asBoolean() && !renderFailed;
                    if (!success) {
                        if (!renderFailed)
                            log.warn("Transcript {}: JavaScript failed or did not return, generation={}, script={}, length={}, browserReady={}, pageReady={}, result={}",
                                    diagnosticId, generation, number, scriptLength, browserReady, pageReady, result);
                        failRendering();
                    } else if (reveal && contentLayout.topControl != webView) {
                        contentLayout.topControl = webView;
                        content.layout(true, true);
                        if (isVisible()) onRevealed();
                    }
                } catch (IOException error) {
                    log.warn("Transcript {}: invalid JavaScript diagnostic result, script={}", diagnosticId, number);
                    failRendering();
                }
                if (completion != null) completion.accept(success);
            }
        };
        webView.executeScript("(function(){try{" + script + ";return {ok:true};}"
                + "catch(error){return {ok:false,errorName:error ? error.name : 'Error'};}})()", receive);
        if (onComplete != null) getDisplay().timerExec(RENDER_TIMEOUT_MS, new Runnable() {
            @Override public void run() {
                if (completed[0]) return;
                if (isDisposed() || expectedGeneration != generation) {
                    completed[0] = true;
                    pending.set(null);
                    return;
                }
                log.warn("Transcript {}: render acknowledgement timed out, cursor={}, script={}", diagnosticId, offset, number);
                receive.accept(null);
            }
        });
    }
}
