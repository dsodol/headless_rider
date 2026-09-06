package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Renders parsed Claude Code transcript entries ({@link CcTranscriptReader.Entry}) into a
 * Markdown document for export. Pure/stateless companion to {@link CcTranscriptReader}: the
 * reader mines entries from CC's on-disk JSONL, this turns the same entries into a portable
 * {@code .md} file. No SWT, no app state — inputs passed explicitly.
 *
 * <p>Tool <em>results</em> are verbose, so they are omitted unless {@code includeToolResults}
 * is set; tool <em>calls</em> are always shown so the flow of what Claude did stays visible.</p>
 */
public final class CcTranscriptMarkdown {
    private static final ObjectMapper mapper = new ObjectMapper();

    private CcTranscriptMarkdown() {}

    /**
     * @param entries            parsed transcript entries, in order
     * @param includeToolResults when false, TOOL_RESULT entries are skipped
     * @param chatName           session display name (header + null-safe)
     * @param workingDir         session working directory (header)
     * @param sessionId          Claude Code session UUID (header)
     * @param model              model label (header; blank -> "default")
     * @param exportedAt         human-readable export timestamp (header)
     */
    static String render(List<CcTranscriptReader.Entry> entries, boolean includeToolResults,
                         String chatName, String workingDir, String sessionId,
                         String model, String exportedAt) {
        return render(entries, includeToolResults, chatName, workingDir, sessionId, model, exportedAt,
                "Claude");
    }

    /**
     * Same as the 7-arg form, with the assistant's display name made explicit so the same
     * renderer serves other agents' transcripts (e.g. "Codex"). {@code assistantName} is used
     * for the assistant section heading and the default document title.
     */
    public static String render(List<CcTranscriptReader.Entry> entries, boolean includeToolResults,
                                String chatName, String workingDir, String sessionId,
                                String model, String exportedAt, String assistantName) {
        StringBuilder sb = new StringBuilder();

        sb.append("# ").append(blank(chatName) ? assistantName + " session" : chatName).append("\n\n");
        sb.append("- **Session:** ").append(nz(sessionId)).append("\n");
        sb.append("- **Working dir:** ").append(nz(workingDir)).append("\n");
        sb.append("- **Model:** ").append(blank(model) ? "default" : model).append("\n");
        sb.append("- **Exported:** ").append(nz(exportedAt)).append("\n\n");
        sb.append("---\n\n");

        for (CcTranscriptReader.Entry e : entries) {
            switch (e.kind()) {
                case USER -> {
                    sb.append("## You\n\n").append(textBlock(e.text()));
                    appendMeta(sb, e.meta());
                }
                case ASSISTANT -> {
                    // Assistant text is already Markdown — emit verbatim.
                    sb.append("## ").append(assistantName).append("\n\n").append(textBlock(e.text()));
                    appendMeta(sb, e.meta());
                }
                case THINKING -> {
                    sb.append("<details><summary>Thinking</summary>\n\n")
                      .append(textBlock(e.text()))
                      .append("</details>\n");
                    appendMeta(sb, e.meta());
                }
                case TOOL_USE -> {
                    sb.append("### Tool call: ").append(nz(e.toolName())).append("\n\n")
                      .append(fenced(prettyJson(e.text()), "json"));
                    appendMeta(sb, e.meta());
                }
                case TOOL_RESULT -> {
                    if (!includeToolResults) continue;
                    sb.append("### Tool result").append(e.isError() ? " (error)" : "").append("\n\n")
                      .append(fenced(nz(e.text()), ""));
                    appendMeta(sb, e.meta());
                }
                case SUMMARY -> {
                    sb.append("> **Summary:** ").append(oneLine(e.text())).append("\n");
                    appendMeta(sb, e.meta());
                }
                case CHANNEL -> {
                    sb.append("> **Channel (").append(nz(e.toolName())).append("):** ")
                      .append(oneLine(e.text())).append("\n");
                    appendMeta(sb, e.meta());
                }
                case SYSTEM -> {
                    sb.append("> **System:** ").append(oneLine(e.text())).append("\n");
                    appendMeta(sb, e.meta());
                }
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    private static void appendMeta(StringBuilder sb, String meta) {
        if (!blank(meta)) sb.append("\n_").append(meta).append("_\n");
    }

    /** Body text followed by a newline; null-safe. Emitted verbatim (already Markdown for assistants). */
    private static String textBlock(String text) {
        String t = nz(text);
        return t.endsWith("\n") ? t : t + "\n";
    }

    /** Pretty-print JSON when it parses, else return the input unchanged. */
    private static String prettyJson(String json) {
        String t = nz(json);
        try {
            return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(mapper.readTree(t));
        } catch (Exception e) {
            return t;
        }
    }

    /**
     * Wrap {@code content} in a fenced code block whose fence is long enough to survive any run
     * of backticks inside the content (a transcript/JSON can contain triple-backticks).
     */
    private static String fenced(String content, String lang) {
        String c = nz(content);
        int max = 0, run = 0;
        for (int i = 0; i < c.length(); i++) {
            if (c.charAt(i) == '`') { run++; if (run > max) max = run; }
            else run = 0;
        }
        String fence = "`".repeat(Math.max(3, max + 1));
        return fence + nz(lang) + "\n" + c + (c.endsWith("\n") ? "" : "\n") + fence + "\n";
    }

    /** Collapse newlines/runs of whitespace to single spaces (for one-line blockquotes). */
    private static String oneLine(String s) {
        return nz(s).replaceAll("\\s+", " ").trim();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
