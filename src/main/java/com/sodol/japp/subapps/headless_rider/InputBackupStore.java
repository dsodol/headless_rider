package com.sodol.japp.subapps.headless_rider;

import com.sodol.japp.core.App;
import com.sodol.japp.core.Globals;
import com.sodol.japp.shared.ChatInputArea;
import org.eclipse.swt.SWT;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Regular pickup of a chat frame's input draft, so a crash or close never loses
 * typed-but-unsent text, plus the read side used by {@link InputBackupDialog}.
 *
 * <p>Write side (one instance per frame): a focus-gated, change-gated periodic snapshot
 * of the input area to {@code data_runtime/input_backup/<timestamp>_<kind>_d<n>_<seq>.txt},
 * and an explicit {@link #save(String)} on every send. Attach with {@link #attach(ChatInputArea)};
 * the store hooks the input's focus events itself. Call {@link #stop()} when the frame closes.</p>
 *
 * <p>Read side ({@link #list(App)}): every backup from every frame kind, newest first.
 * The two folders the CC UI and Codex frames wrote before this class existed are read
 * too, so older drafts still show up.</p>
 */
public class InputBackupStore {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private static final int BACKUP_INTERVAL_MS = 10_000;
    private static final String BACKUP_DIR = "data_runtime/input_backup";
    private static final int MAX_LISTED = 500;

    /** Which frame wrote a backup. {@code tag} is the filename token, {@code label} the UI text. */
    public enum Kind {
        HR("hr", "HR"),
        CC_UI("cc", "CC UI"),
        CODEX("codex", "Codex"),
        UCAI("ucai", "UCAI");

        public final String tag;
        public final String label;

        Kind(String tag, String label) {
            this.tag = tag;
            this.label = label;
        }

        static Kind fromTag(String tag) {
            for (Kind k : values()) if (k.tag.equals(tag)) return k;
            return null;
        }
    }

    // Folders written before the store existed: no kind token in the filename, kind is
    // implied by the folder. Read-only from now on.
    private static final Object[][] LEGACY_DIRS = {
            {"data_runtime/cc_ui_input_backup", Kind.CC_UI},
            {"data_runtime/codex_ui_input_backup", Kind.CODEX},
    };

    // <timestamp>_<kind>_d<frame>_<seq>.txt   (kind optional: legacy files have none)
    private static final Pattern FILE_NAME = Pattern.compile(
            "^(\\d{4}_\\d{2}_\\d{2}_\\d{2}_\\d{2}_\\d{2})_(?:([a-z]+)_)?d(\\d+)_(\\d+)(?:_[a-f0-9-]+)?\\.txt$");

    /** One backup file, already read. */
    public record Entry(LocalDateTime time, Kind kind, int frameNumber, int seq, Path file, String text) {
        /** First non-blank line, trimmed, for list rows. */
        public String firstLine() {
            for (String line : text.split("\\R")) {
                String t = line.trim();
                if (!t.isEmpty()) return t;
            }
            return "";
        }
    }

    private final App app;
    private final Kind kind;
    private final int displayNumber;
    private ChatInputArea inputArea;
    private String lastBackedUpText = "";
    private boolean timerActive = false;
    // Monotonic per-frame counter so two backups in the same wall-clock second (the timestamp
    // format is second-resolution) get distinct filenames instead of overwriting each other.
    private int seq = 0;

    public InputBackupStore(App app, Kind kind, int displayNumber) {
        this.app = app;
        this.kind = kind;
        this.displayNumber = displayNumber;
    }

    // =========================================================================
    // Write side
    // =========================================================================

    /** Hook the input's focus events: the periodic pickup runs only while the input is focused. */
    public void attach(ChatInputArea inputArea) {
        this.inputArea = inputArea;
        inputArea.getInputText().addListener(SWT.FocusIn, e -> startTimer());
        inputArea.getInputText().addListener(SWT.FocusOut, e -> stopTimer());
    }

    /** Explicit snapshot, used on send so a submitted message is on disk before delivery. */
    public void save(String text) {
        if (text == null || text.isBlank()) return;
        try {
            Path dir = app.getWorkingDirectory().resolve(BACKUP_DIR);
            Files.createDirectories(dir);
            String timestamp = LocalDateTime.now().format(Globals.FILENAME_TIMESTAMP_FORMAT);
            Path file = dir.resolve(timestamp + "_" + kind.tag + "_d" + displayNumber + "_" + (++seq) + "_" + java.util.UUID.randomUUID() + ".txt");
            Files.writeString(file, text, StandardCharsets.UTF_8);
            log.trace("{} #{} input backed up to {}", kind.label, displayNumber, file.getFileName());
        } catch (IOException e) {
            log.warn("{} #{} failed to backup input: {}", kind.label, displayNumber, e.getMessage());
        }
    }

    /** Stop the periodic pickup (frame closing). */
    public void stop() {
        stopTimer();
    }

    private void startTimer() {
        if (timerActive) return;
        timerActive = true;
        scheduleCheck();
        log.trace("{} #{} input backup timer started", kind.label, displayNumber);
    }

    private void stopTimer() {
        timerActive = false;
        log.trace("{} #{} input backup timer stopped", kind.label, displayNumber);
    }

    private void scheduleCheck() {
        if (!timerActive || inputArea == null || inputArea.isDisposed()) return;
        inputArea.getDisplay().timerExec(BACKUP_INTERVAL_MS, this::checkAndBackup);
    }

    private void checkAndBackup() {
        if (!timerActive || inputArea == null || inputArea.isDisposed()) return;
        String current = inputArea.getText();
        if (current != null && !current.isEmpty() && !current.equals(lastBackedUpText)) {
            save(current);
            lastBackedUpText = current;
        }
        scheduleCheck();
    }

    // =========================================================================
    // Read side
    // =========================================================================

    /** Every backup from every frame kind, newest first, capped at {@value #MAX_LISTED}. */
    public static List<Entry> list(App app) {
        List<Entry> entries = new ArrayList<>();
        collect(app.getWorkingDirectory().resolve(BACKUP_DIR), null, entries);
        for (Object[] legacy : LEGACY_DIRS) {
            collect(app.getWorkingDirectory().resolve((String) legacy[0]), (Kind) legacy[1], entries);
        }
        entries.sort(Comparator.comparing(Entry::time).thenComparingInt(Entry::seq).reversed());
        if (entries.size() > MAX_LISTED) {
            entries = new ArrayList<>(entries.subList(0, MAX_LISTED));
        }
        return entries;
    }

    /** Parse and read every backup file in {@code dir}; {@code impliedKind} for legacy folders. */
    private static void collect(Path dir, Kind impliedKind, List<Entry> out) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                Entry e = parse(file, impliedKind);
                if (e != null) out.add(e);
            }
        } catch (IOException e) {
            log.warn("Failed to list input backups in {}: {}", dir, e.getMessage());
        }
    }

    private static Entry parse(Path file, Kind impliedKind) {
        Matcher m = FILE_NAME.matcher(file.getFileName().toString());
        if (!m.matches()) return null;
        LocalDateTime time;
        try {
            time = LocalDateTime.parse(m.group(1), Globals.FILENAME_TIMESTAMP_FORMAT);
        } catch (DateTimeParseException e) {
            return null;
        }
        Kind kind = m.group(2) != null ? Kind.fromTag(m.group(2)) : impliedKind;
        if (kind == null) return null;
        int frame = Integer.parseInt(m.group(3));
        int seq = Integer.parseInt(m.group(4));
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("Failed to read input backup {}: {}", file, e.getMessage());
            return null;
        }
        return new Entry(time, kind, frame, seq, file, text);
    }
}
