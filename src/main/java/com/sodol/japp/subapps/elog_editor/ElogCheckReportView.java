package com.sodol.japp.subapps.elog_editor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.japp.core.App;
import com.sodol.headless_rider.elog.CheckReport;
import com.sodol.japp.webview2.DS_WebView2;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Composite;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * WebView2 showing a check report as HTML with clickable locations. Used by the project frame's
 * Check tab and by the check pane under an editor. The page is served in-process through the
 * virtual host, so nothing is fetched from the network. A click on a file or line:column link
 * calls {@link Navigator#open}.
 */
final class ElogCheckReportView extends Composite {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String VIRTUAL_BASE = "https://virtual.local/elog_check/";
    private static final String REPORT_PAGE = "report.html";

    interface Navigator {
        void open(Path file, int line, int column);
    }

    private final Navigator navigator;
    private final DS_WebView2 webView;
    private boolean ready;
    private byte[] html;
    private int version;

    ElogCheckReportView(Composite parent, App app, String placeholder, Navigator navigator) {
        super(parent, SWT.NONE);
        this.navigator = navigator;
        setLayout(new FillLayout());
        html = page("<p class=\"muted\">" + escape(placeholder) + "</p>").getBytes(StandardCharsets.UTF_8);
        Path userDataPath = app.getWorkingDirectory().toAbsolutePath().resolve("data_runtime/webview2_elog_editor");
        webView = new DS_WebView2(this, SWT.NONE, this::onWebViewReady, userDataPath, true);
    }

    private void onWebViewReady() {
        webView.restrictToVirtualHost(VIRTUAL_BASE, request ->
                request.setResponse(200, "OK", "text/html; charset=utf-8", html));
        webView.addMessageListener(this::handleMessage);
        ready = true;
        navigate();
    }

    private void navigate() {
        if (!ready || webView.isDisposed()) return;
        version++;
        webView.navigate(VIRTUAL_BASE + REPORT_PAGE + "?v=" + version);
    }

    private void handleMessage(String message) {
        JsonNode node;
        try {
            node = JSON.readTree(message);
        } catch (IOException ex) {
            log.error("Bad Elog check report message: {}", message, ex);
            return;
        }
        getDisplay().asyncExec(() -> {
            if (isDisposed() || !node.path("type").asText("").equals("open")) return;
            String path = node.path("path").asText("");
            navigator.open(path.isEmpty() ? null : Path.of(path), node.path("line").asInt(1), node.path("column").asInt(1));
        });
    }

    void show(CheckReport report) {
        html = page(render(report)).getBytes(StandardCharsets.UTF_8);
        navigate();
    }

    void showError(String error) {
        html = page("<p class=\"error\">" + escape(error) + "</p>").getBytes(StandardCharsets.UTF_8);
        navigate();
    }

    // =========================================================================
    // HTML
    // =========================================================================

    private static String render(CheckReport report) {
        StringBuilder html = new StringBuilder();
        int errors = report.errors();
        int warnings = report.warnings();
        html.append("<h2>").append(escape(report.title())).append("</h2>");
        html.append("<p class=\"summary\">");
        if (report.single()) {
            html.append(report.file() == null ? "Unsaved document" : link(report.file(), 1, 1, report.file().toString()));
        } else {
            html.append(report.files()).append(" files")
                    .append(report.syslibIncluded() ? " including syslib" : ", syslib not checked");
        }
        html.append(", ").append(report.millis()).append(" ms, engine ").append(escape(report.engine())).append(". ");
        if (report.findings().isEmpty()) {
            html.append("<span class=\"ok\">No problems found.</span></p>");
            return html.toString();
        }
        html.append("<span class=\"err\">").append(errors).append(" errors</span>, <span class=\"warn\">")
                .append(warnings).append(" warnings</span>: ")
                .append(report.count("syntax")).append(" syntax, ")
                .append(report.count("keyword")).append(" keyword, ")
                .append(report.count("name")).append(" name resolution.</p>");
        html.append("<p class=\"muted\">Name resolution is source-level: members reached through inferred relationships"
                + " may be reported although Omega would resolve them.</p>");
        Path currentFile = null;
        boolean open = false;
        for (CheckReport.Finding finding : report.findings()) {
            if (!open || !java.util.Objects.equals(finding.file(), currentFile)) {
                if (open) html.append("</table>");
                currentFile = finding.file();
                open = true;
                if (!report.single()) html.append("<h3>").append(link(currentFile, 1, 1, String.valueOf(currentFile))).append("</h3>");
                html.append("<table>");
            }
            String severity = finding.severity().equals("error") ? "err" : "warn";
            html.append("<tr><td class=\"sev ").append(severity).append("\">")
                    .append(escape(finding.severity())).append("</td><td class=\"pos\">")
                    .append(link(finding.file(), finding.line(), finding.column(), finding.line() + ":" + finding.column()))
                    .append("</td><td class=\"cat\">").append(escape(finding.category()))
                    .append("</td><td>").append(escape(finding.message())).append("</td></tr>");
        }
        if (open) html.append("</table>");
        return html.toString();
    }

    /** A null file (unsaved document) still links: the navigator receives an empty path and the editor decides. */
    private static String link(Path file, int line, int column, String text) {
        return "<a href=\"#\" data-path=\"" + (file == null ? "" : escape(file.toString())) + "\" data-line=\"" + line
                + "\" data-column=\"" + column + "\">" + escape(text) + "</a>";
    }

    private static String page(String body) {
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Elog check</title><style>"
                + "body{font-family:Segoe UI,sans-serif;font-size:13px;margin:12px;color:#222;background:#fff}"
                + "h2{font-size:16px;margin:0 0 6px 0}h3{font-size:13px;margin:14px 0 4px 0;font-weight:600}"
                + "table{border-collapse:collapse;width:100%}td{padding:2px 8px 2px 0;vertical-align:top;border-bottom:1px solid #eee}"
                + "td.sev{width:60px;font-weight:600}td.pos{width:70px;white-space:nowrap}td.cat{width:70px;color:#666}"
                + ".err{color:#b00020}.warn{color:#9a6700}.ok{color:#1b7f3b;font-weight:600}"
                + ".muted{color:#777}.error{color:#b00020}.summary{margin:0 0 4px 0}"
                + "a{color:#0b5cad;text-decoration:none}a:hover{text-decoration:underline}"
                + "</style></head><body>" + body
                + "<script>document.addEventListener('click',function(e){var a=e.target.closest('a[data-path]');"
                + "if(!a)return;e.preventDefault();chrome.webview.postMessage(JSON.stringify({type:'open',path:a.dataset.path,"
                + "line:parseInt(a.dataset.line,10),column:parseInt(a.dataset.column,10)}));});</script></body></html>";
    }

    private static String escape(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '&' -> out.append("&amp;");
                case '"' -> out.append("&quot;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
