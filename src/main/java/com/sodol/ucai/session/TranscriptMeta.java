package com.sodol.ucai.session;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/** Transcript footers in HR's format: local "yyyy-MM-dd HH:mm:ss", plus " | took 2.3s | ctx 12.3K / 256K (5%)" on replies. */
public final class TranscriptMeta {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private TranscriptMeta() { }

    public static String time(Instant instant) {
        return TIME.format(LocalDateTime.ofInstant(instant, ZoneId.systemDefault()));
    }

    /** An ISO-8601 instant from a native event, or the saved event time when absent or malformed. */
    public static String time(String iso, Instant fallback) {
        if (iso != null && !iso.isBlank()) {
            try { return time(Instant.parse(iso)); }
            catch (RuntimeException invalid) { /* Use the saved event time. */ }
        }
        return time(fallback);
    }

    public static String took(long millis) {
        return millis < 0 ? "" : " | took " + duration(millis);
    }

    /** Prompt tokens used, with the window and percentage when the window is known. */
    public static String context(long used, long window) {
        if (used <= 0) return "";
        if (window <= 0) return " | ctx " + tokens(used);
        return " | ctx " + tokens(used) + " / " + tokens(window) + " (" + Math.round(used * 100.0 / window) + "%)";
    }

    public static String duration(long millis) {
        if (millis < 1000) return millis + "ms";
        double seconds = millis / 1000.0;
        if (seconds < 60) return String.format("%.1fs", seconds);
        long minutes = (long) (seconds / 60);
        return minutes + "m " + Math.round(seconds - minutes * 60) + "s";
    }

    public static String tokens(long count) {
        if (count >= 1_000_000) return String.format("%.1fM", count / 1_000_000.0);
        if (count >= 1_000) return String.format("%.1fK", count / 1_000.0);
        return Long.toString(count);
    }
}
