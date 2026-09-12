// Copy of com.sodol.elog_engine.Analysis from the elog_ide project: what the analyze route returns.
package com.sodol.headless_rider.elog;

import java.util.List;
import java.util.Map;

/**
 * Syntax analysis of one document as the editor page consumes it: coloured spans, ranges for
 * extend-selection, matching bracket offsets and syntax issues. Offsets are UTF-16 indexes into the
 * analyzed text. {@code error} is set when the engine could not analyze at all.
 *
 * @param spans token spans with an ink name the page maps to a colour: keyword, predicate, comment,
 *              string, number, operator, bracket, error
 */
public record Analysis(List<Span> spans, List<Range> ranges, Map<Integer, Integer> pairs, List<Issue> issues, String error) {
    public record Span(int start, int end, String ink) {}

    public record Range(int start, int end) {}

    public record Issue(int start, int end, String message) {}

    public static Analysis failed(String error) {
        return new Analysis(List.of(), List.of(), Map.of(), List.of(), error);
    }

    /** One line for the status bar. */
    public String summary() {
        return error != null ? error : issues.size() + " syntax issues";
    }
}
