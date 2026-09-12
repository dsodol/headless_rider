// Copy of com.sodol.elog_engine.AssistResult from the elog_ide project: what the assist route returns.
package com.sodol.headless_rider.elog;

import java.nio.file.Path;
import java.util.List;

/**
 * Answer to a completion, definition, hover or usages request. {@code from} and {@code to} delimit
 * the word at the caret that a completion replaces. An item without a file is not navigable
 * (a keyword or package suggestion).
 */
public record AssistResult(String kind, int from, int to, String message, List<Item> items) {
    public record Item(String label, String insertText, String detail, Path file, int start, int end, int line) {
        public boolean navigable() { return file != null; }
    }

    public static AssistResult empty(String kind, int offset, String message) {
        return new AssistResult(kind, offset, offset, message, List.of());
    }
}
