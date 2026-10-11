package com.sodol.japp.subapps.ucai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.core.App;
import com.sodol.japp.core.swt.DS_SashForm;
import com.sodol.japp.subapps.headless_rider.TranscriptView;
import com.sodol.ucai.codex.CodexTranscript;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.ucai.codex.CodexHistory;
import com.sodol.ucai.codex.CodexImports;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.invoke.MethodHandles;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/** HR-style modal native-history picker. Native and database reads never run on SWT. */
public final class CodexImportDialog implements DS_SingleRowCfg {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());
    public interface SaveAction { void save(CodexImportDialog dialog); }
    @DS_ORM protected int dialogWidth = 1400;
    @DS_ORM protected int dialogHeight = 850;
    @DS_ORM protected boolean includeSubagents;
    @DS_ORM protected boolean previewShowAll;
    @DS_ORM protected int listWeight = 2;
    @DS_ORM protected int previewWeight = 3;
    private final Shell shell;
    private final Display display;
    private final CodexImports imports;
    private final SaveAction save;
    private final ExecutorService worker;
    private final Set<String> listed = new HashSet<>();
    private Text search, name, directory, identity;
    private Table table;
    private Label status, explanation, previewTitle;
    private DS_SashForm sash;
    private TranscriptView preview;
    private volatile TranscriptView.IncrementalSource previewSource = CodexTranscript.note("Select a session to preview its conversation.", false);
    private Future<?> previewTask;
    private long previewGeneration;
    private Button find, archived, subagents, more, browse, ok, cancel;
    private String nextCursor;
    private boolean loading, busy;

    public CodexImportDialog(Shell parent, App app, String projectName, CodexImports imports, SaveAction save) {
        loadCfg();
        this.imports = imports;
        this.save = save;
        display = parent.getDisplay();
        worker = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override public Thread newThread(Runnable work) {
                Thread thread = new Thread(work, "ucai-codex-import-list");
                thread.setDaemon(true);
                return thread;
            }
        });
        shell = new Shell(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        shell.setText("Import Codex Session — " + projectName);
        shell.setLayout(new GridLayout(1, false));
        sash = new DS_SashForm(shell, SWT.HORIZONTAL);
        sash.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        Composite list = new Composite(sash, SWT.NONE);
        GridLayout listLayout = new GridLayout(1, false);
        listLayout.marginWidth = listLayout.marginHeight = 0;
        list.setLayout(listLayout);
        Composite filters = new Composite(list, SWT.NONE);
        filters.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        filters.setLayout(new GridLayout(3, false));
        new Label(filters, SWT.NONE).setText("Title:");
        search = new Text(filters, SWT.SINGLE | SWT.BORDER);
        search.setMessage("All saved Codex sessions");
        search.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        search.addListener(SWT.DefaultSelection, new Listener() {
            @Override public void handleEvent(Event event) { load(false); }
        });
        find = button(filters, "Search", this::refresh);
        Composite options = new Composite(list, SWT.NONE);
        options.setLayout(new GridLayout(2, false));
        archived = new Button(options, SWT.CHECK);
        archived.setText("Archived sessions");
        subagents = new Button(options, SWT.CHECK);
        subagents.setText("Include subagents");
        subagents.setSelection(includeSubagents);
        Listener filter = new Listener() {
            @Override public void handleEvent(Event event) { load(false); }
        };
        archived.addListener(SWT.Selection, filter);
        subagents.addListener(SWT.Selection, filter);
        table = new Table(list, SWT.SINGLE | SWT.BORDER | SWT.FULL_SELECTION | SWT.V_SCROLL | SWT.H_SCROLL);
        table.setHeaderVisible(true);
        table.setLinesVisible(true);
        table.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        String[] titles = { "Session", "Working directory", "Updated", "Source", "UCAI" };
        int[] widths = { 240, 230, 135, 100, 120 };
        for (int i = 0; i < titles.length; i++) {
            TableColumn column = new TableColumn(table, SWT.LEFT);
            column.setText(titles[i]);
            column.setWidth(widths[i]);
        }
        table.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { selected(); }
        });
        table.addListener(SWT.DefaultSelection, new Listener() {
            @Override public void handleEvent(Event event) { previewSelected(); }
        });
        Composite paging = new Composite(list, SWT.NONE);
        paging.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        paging.setLayout(new GridLayout(2, false));
        status = new Label(paging, SWT.WRAP);
        status.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        more = button(paging, "Load More", this::loadMore);
        Composite conversation = new Composite(sash, SWT.NONE);
        GridLayout previewLayout = new GridLayout(1, false);
        previewLayout.marginWidth = previewLayout.marginHeight = 0;
        conversation.setLayout(previewLayout);
        previewTitle = new Label(conversation, SWT.WRAP);
        previewTitle.setText("Conversation Preview");
        previewTitle.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        preview = new TranscriptView(conversation, app, new TranscriptView.IncrementalSource() {
            @Override public TranscriptView.Batch read(long cursor, boolean showAll) throws Exception {
                return previewSource.read(cursor, showAll);
            }
        }, "Codex:", previewShowAll, new Consumer<Boolean>() {
            @Override public void accept(Boolean value) { previewShowAll = value; }
        });
        preview.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        sash.setWeights(Math.max(1, listWeight), Math.max(1, previewWeight));
        Composite details = new Composite(shell, SWT.NONE);
        details.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        details.setLayout(new GridLayout(2, false));
        identity = field(details, "Native thread", "");
        identity.setEditable(false);
        name = field(details, "Name", "");
        new Label(details, SWT.NONE).setText("Working directory:");
        Composite directoryRow = new Composite(details, SWT.NONE);
        directoryRow.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        GridLayout directoryLayout = new GridLayout(2, false);
        directoryLayout.marginWidth = 0;
        directoryLayout.marginHeight = 0;
        directoryRow.setLayout(directoryLayout);
        directory = new Text(directoryRow, SWT.SINGLE | SWT.BORDER);
        directory.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        browse = button(directoryRow, "Browse...", this::browse);
        explanation = new Label(shell, SWT.WRAP);
        explanation.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        explanation.setText("Imports saved history and continues the same Codex thread. Project defaults apply on the next connection.");
        Composite buttons = new Composite(shell, SWT.NONE);
        buttons.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, false, false));
        buttons.setLayout(new GridLayout(2, true));
        ok = button(buttons, "Import", this::accept);
        cancel = button(buttons, "Cancel", shell::dispose);
        // Enter/double-click in the list is for exploration. Import always uses its explicit button.
        Rectangle area = parent.getMonitor().getClientArea();
        shell.setSize(Math.min(dialogWidth, area.width), Math.min(dialogHeight, area.height));
        shell.setMinimumSize(Math.min(900, area.width), Math.min(600, area.height));
        Rectangle bounds = parent.getBounds();
        Rectangle size = shell.getBounds();
        shell.setLocation(Math.max(area.x, Math.min(bounds.x + (bounds.width - size.width) / 2, area.x + area.width - size.width)),
                Math.max(area.y, Math.min(bounds.y + (bounds.height - size.height) / 2, area.y + area.height - size.height)));
        shell.addListener(SWT.Close, new Listener() {
            @Override public void handleEvent(Event event) { event.doit = !busy; }
        });
        shell.addListener(SWT.Dispose, new Listener() {
            @Override public void handleEvent(Event event) {
                dialogWidth = shell.getSize().x;
                dialogHeight = shell.getSize().y;
                includeSubagents = subagents.getSelection();
                int[] weights = sash.getWeights();
                listWeight = weights[0];
                previewWeight = weights[1];
                previewGeneration++;
                if (previewTask != null) previewTask.cancel(true);
                worker.shutdownNow();
                saveCfg();
            }
        });
        controls();
    }

    public void open() { shell.open(); load(false); }
    public Shell getShell() { return shell; }
    public boolean isDisposed() { return shell.isDisposed(); }
    public String threadId() { return identity.getText(); }
    public String name() { return name.getText(); }
    public String directory() { return directory.getText(); }

    public UUID existingSession() {
        JsonNode selected = selection();
        return selected == null || !selected.path("ucai").hasNonNull("sessionId") ? null
                : UUID.fromString(selected.path("ucai").path("sessionId").asText());
    }

    public void setBusy(boolean value) {
        busy = value;
        if (value) status.setText("Importing saved history…");
        else if (!loading) status.setText(table.getItemCount() + " sessions listed");
        controls();
    }

    private void refresh() { load(false); }
    private void loadMore() { load(true); }

    private void load(final boolean append) {
        if (busy || loading || shell.isDisposed() || append && nextCursor == null) return;
        final String cursor = append ? nextCursor : null;
        final String title = search.getText();
        final boolean archivedOnly = archived.getSelection();
        final boolean children = subagents.getSelection();
        loading = true;
        if (!append) {
            table.removeAll();
            listed.clear();
            nextCursor = null;
            selected();
        }
        status.setText("Reading saved Codex sessions…");
        controls();
        worker.submit(new Runnable() {
            @Override public void run() {
                try {
                    final ObjectNode page = imports.list(cursor, 50, title, archivedOnly, children);
                    if (display.isDisposed()) return;
                    display.asyncExec(new Runnable() {
                        @Override public void run() {
                            if (shell.isDisposed()) return;
                            for (JsonNode thread : page.path("data")) {
                                if (!listed.add(thread.path("id").asText())) continue;
                                TableItem row = new TableItem(table, SWT.NONE);
                                row.setData(thread);
                                JsonNode source = thread.path("source");
                                String sourceName = source.isTextual() ? source.asText() : source.toString();
                                String time = thread.path("updatedAt").canConvertToLong()
                                        ? TIME.format(Instant.ofEpochSecond(thread.path("updatedAt").longValue())) : "";
                                row.setText(new String[] { CodexHistory.title(thread), thread.path("cwd").asText(),
                                        time, sourceName, thread.has("ucai") ? "Already imported" : "" });
                            }
                            nextCursor = page.path("nextCursor").asText(null);
                            if (nextCursor != null && (nextCursor.isBlank() || nextCursor.equals(cursor))) nextCursor = null;
                            loading = false;
                            status.setText(table.getItemCount() == 0 ? "No saved sessions found." : table.getItemCount() + " sessions listed");
                            controls();
                        }
                    });
                } catch (final Exception error) {
                    log.warn("Could not list native Codex history", error);
                    if (display.isDisposed()) return;
                    display.asyncExec(new Runnable() {
                        @Override public void run() {
                            if (shell.isDisposed()) return;
                            loading = false;
                            Throwable cause = error;
                            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
                            status.setText("Could not read Codex history: " + cause.getMessage());
                            controls();
                            shell.layout(true, true);
                        }
                    });
                }
            }
        });
    }

    private JsonNode selection() {
        return table.getSelectionCount() == 0 ? null : (JsonNode) table.getSelection()[0].getData();
    }

    private void selected() {
        JsonNode thread = selection();
        identity.setText(thread == null ? "" : thread.path("id").asText());
        name.setText(thread == null ? "" : CodexHistory.title(thread));
        directory.setText(thread == null ? "" : thread.path("cwd").asText());
        explanation.setText(thread != null && thread.has("ucai")
                ? "This thread is already in UCAI. Open its existing session; its settings and draft are preserved."
                : archived.getSelection()
                ? "Imports archived history. Restore the thread in Codex before continuing it. Project defaults apply on connection."
                : "Imports saved history and continues the same Codex thread. Project defaults apply on the next connection.");
        previewSelected();
        controls();
    }

    /** Selection changes invalidate both native reads and renderer callbacks for the previous session. */
    private void previewSelected() {
        if (busy || shell.isDisposed()) return;
        final JsonNode selected = selection();
        final long generation = ++previewGeneration;
        if (previewTask != null) previewTask.cancel(true);
        previewTask = null;
        previewSource = CodexTranscript.note(selected == null
                ? "Select a session to preview its conversation." : "Loading saved conversation…", false);
        previewTitle.setText(selected == null ? "Conversation Preview"
                : "Preview — " + CodexHistory.title(selected));
        previewTitle.getParent().layout(true, true);
        preview.reload();
        if (selected == null) return;
        final String id = selected.path("id").asText();
        previewTask = worker.submit(new Runnable() {
            @Override public void run() {
                try {
                    final ObjectNode thread = imports.read(id);
                    final TranscriptView.IncrementalSource source = CodexTranscript.snapshot(thread);
                    if (display.isDisposed() || Thread.currentThread().isInterrupted()) return;
                    display.asyncExec(new Runnable() {
                        @Override public void run() {
                            if (shell.isDisposed() || generation != previewGeneration) return;
                            previewSource = source;
                            preview.reload();
                        }
                    });
                } catch (final Exception error) {
                    if (Thread.currentThread().isInterrupted() || error instanceof InterruptedException || display.isDisposed()) return;
                    display.asyncExec(new Runnable() {
                        @Override public void run() {
                            if (shell.isDisposed() || generation != previewGeneration) return;
                            log.warn("Could not preview native Codex session {}", id, error);
                            Throwable cause = error;
                            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
                            previewSource = CodexTranscript.note("Could not preview this session: " + cause.getMessage()
                                    + "\nDouble-click the selected session to retry.", true);
                            preview.reload();
                        }
                    });
                }
            }
        });
    }

    private void controls() {
        boolean editable = !loading && !busy;
        boolean selected = selection() != null;
        boolean existing = selected && selection().has("ucai");
        search.setEnabled(editable);
        find.setEnabled(editable);
        archived.setEnabled(editable);
        subagents.setEnabled(editable);
        table.setEnabled(editable);
        more.setEnabled(editable && nextCursor != null);
        name.setEnabled(editable && selected && !existing);
        directory.setEnabled(editable && selected && !existing);
        browse.setEnabled(editable && selected && !existing);
        ok.setText(existing ? "Open Existing" : "Import");
        ok.setEnabled(editable && selected);
        cancel.setEnabled(!busy);
    }

    private void accept() { if (!loading && !busy && selection() != null) save.save(this); }

    private void browse() {
        DirectoryDialog dialog = new DirectoryDialog(shell);
        dialog.setFilterPath(directory.getText());
        String chosen = dialog.open();
        if (chosen != null) directory.setText(chosen);
    }

    private static Text field(Composite parent, String label, String value) {
        new Label(parent, SWT.NONE).setText(label + ":");
        Text text = new Text(parent, SWT.SINGLE | SWT.BORDER);
        text.setText(value);
        text.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        return text;
    }

    private static Button button(Composite parent, String title, final Runnable action) {
        Button result = new Button(parent, SWT.PUSH);
        result.setText(title);
        result.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { action.run(); }
        });
        return result;
    }
}
