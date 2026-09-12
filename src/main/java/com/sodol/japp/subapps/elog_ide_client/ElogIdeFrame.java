package com.sodol.japp.subapps.elog_ide_client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.japp.core.ContentFrame;
import com.sodol.japp.core.PanelName;
import com.sodol.japp.core.SectionedBar3;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.japp.webview2.DS_WebView2;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.program.Program;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

/**
 * One tab showing the ElogIdeWeb page in a WebView2. The page is served by the ElogIdeWeb process
 * and does the editing itself; this frame chooses the URL, waits for the server when it is not up
 * yet, and remembers which project the tab shows so a pinned tab comes back on the same project.
 *
 * <p>Without a project the tab shows the page's project picker; picking a project there changes
 * the page URL, which the source-changed listener turns into the persisted project id and the
 * tab title. Multi-instance: closing disposes the tab. Unsaved edits live in the ElogIdeWeb
 * process, so closing here loses nothing.
 *
 * <p>HTTP calls (the server probe, the project name lookup) run on the shared client's own
 * threads and hop back to the SWT thread with asyncExec; nothing here blocks the UI.
 */
public class ElogIdeFrame extends ContentFrame implements DS_SingleRowCfg {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int PROBE_MS = 1000;
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(2);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();

    @DS_ORM protected String projectId = "";
    @DS_ORM protected String projectName = "";

    private final ElogIdeClientSubapp subapp;
    private SectionedBar3 toolbar;
    private Label statusLabel;
    private DS_WebView2 webView;
    private boolean webViewReady;
    /** URL to show once the server answers; null when nothing is pending. */
    private String pendingUrl;
    /** True while the probe timer is running; the probe result reschedules itself until the server answers. */
    private boolean probing;
    /** Name lookups carry the value at their start; a result for an older project is dropped. */
    private int nameLookup;

    public ElogIdeFrame(ElogIdeClientSubapp subapp, String projectId, String projectName) {
        super(subapp);
        this.subapp = subapp;
        this.projectId = projectId == null ? "" : projectId;
        this.projectName = projectName == null ? "" : projectName;
    }

    String projectId() { return projectId; }

    /** Null-safe: the ContentFrame constructor asks for the title before this class's fields are initialized. */
    @Override
    public String getTitle() {
        if (projectName != null && !projectName.isEmpty()) return "Elog: " + projectName;
        if (projectId != null && !projectId.isEmpty()) return "Elog: " + projectId;
        return "Elog IDE";
    }

    @Override
    public PanelName getDefaultPanel() { return PanelName.CENTER_LEFT; }

    @Override
    public void createContent() {
        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        layout.verticalSpacing = 0;
        setLayout(layout);

        toolbar = new SectionedBar3(this, getApp().getAppFontDataCfg().toFontData());
        SectionedBar3.ToolbarSection left = toolbar.getSectionLeft();
        left.addButton("Projects", "Back to the project picker", () -> open(pickerUrl()));
        left.addButton("Reload", "Load the page again", this::reload);
        SectionedBar3.ToolbarSection right = toolbar.getSectionRight();
        right.addButton("Browser", "Open this page in the default browser", this::openInBrowser);
        statusLabel = right.addLabel("Creating WebView2...");
        toolbar.enableWrapping();
        toolbar.requestLayout();

        Path userDataPath = getApp().getWorkingDirectory().toAbsolutePath().resolve("data_runtime/webview2_userdata");
        webView = new DS_WebView2(this, SWT.NONE, this::onWebViewReady, userDataPath);
        webView.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        pendingUrl = pageUrl();
        // The tab was registered with the default title before the fields were set.
        setTabTitle(getTitle());
        addDisposeListener(e -> {
            probing = false;
            nameLookup++;
        });
    }

    private void onWebViewReady() {
        if (isDisposed()) return;
        webViewReady = true;
        webView.setSourceChangedListener(this::sourceChanged);
        webView.setAcceleratorKeyFilter(this::allowAcceleratorKey);
        if (pendingUrl != null) startProbe();
    }

    // =========================================================================
    // URLs
    // =========================================================================

    private String pickerUrl() {
        return subapp.serverUrl() + "/";
    }

    /** The picker without a project, else the editor window of the project. */
    private String pageUrl() {
        if (projectId.isEmpty()) return pickerUrl();
        return pickerUrl() + "?project=" + URLEncoder.encode(projectId, StandardCharsets.UTF_8);
    }

    /** What the page currently shows, when it is one of the server's pages; else the page for the persisted project. */
    private String currentUrl() {
        String source = webViewReady ? webView.getSource() : null;
        if (source != null && source.startsWith(subapp.serverUrl())) return source;
        return pageUrl();
    }

    /** Show {@code url} as soon as the server answers. Called on the SWT thread. */
    private void open(String url) {
        pendingUrl = url;
        if (webViewReady) startProbe();
    }

    private void reload() {
        open(currentUrl());
    }

    /** The server URL option changed: leave the old server's page. */
    void serverChanged() {
        open(pageUrl());
    }

    private void openInBrowser() {
        String url = currentUrl();
        log.debug("Opening {} in the default browser", url);
        Program.launch(url);
    }

    // =========================================================================
    // Waiting for the server, then navigating
    // =========================================================================

    /**
     * Poll the status route once a second until the server answers, then navigate to the pending
     * URL. Navigating straight away would leave the browser's own error page in the tab, which
     * does not recover by itself; the served page does.
     */
    private void startProbe() {
        if (probing || isDisposed()) return;
        probing = true;
        setStatus("Waiting for ElogIdeWeb at " + subapp.serverUrl());
        probe();
    }

    private void probe() {
        if (!probing || isDisposed()) return;
        String statusUrl = subapp.serverUrl() + "/api/status";
        Display display = getDisplay();
        log.trace("Probing {}", statusUrl);
        HttpRequest request = HttpRequest.newBuilder(URI.create(statusUrl)).timeout(HTTP_TIMEOUT).GET().build();
        HTTP.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .thenApply(response -> response.statusCode() == 200)
                .exceptionally(ex -> {
                    log.trace("Probe {} failed: {}", statusUrl, ex.toString());
                    return false;
                })
                .thenAccept(up -> {
                    if (display.isDisposed()) return;
                    display.asyncExec(() -> probeAnswered(up, display));
                });
    }

    /** On the SWT thread with the probe result: navigate, or try again in a second. */
    private void probeAnswered(boolean up, Display display) {
        if (!probing || isDisposed()) return;
        if (!up) {
            display.timerExec(PROBE_MS, this::probe);
            return;
        }
        probing = false;
        String target = pendingUrl;
        pendingUrl = null;
        if (target != null) navigate(target);
    }

    private void navigate(String url) {
        if (!webViewReady || webView.isDisposed()) return;
        setStatus("Loading...");
        log.debug("Elog IDE tab navigating to {}", url);
        webView.navigate(url, () -> {
            if (isDisposed()) return;
            setStatus(projectName.isEmpty() ? "" : projectName);
        });
    }

    // =========================================================================
    // Project tracking
    // =========================================================================

    /** The page moved: the picker (no project) or a project window. Called by WebView2 on the SWT thread. */
    private void sourceChanged(String url) {
        if (isDisposed() || url == null || !url.startsWith(subapp.serverUrl())) return;
        String id = queryParameter(url, "project");
        if (id.equals(projectId)) return;
        projectId = id;
        projectName = "";
        setTabTitle(getTitle());
        log.debug("Elog IDE tab now shows project '{}'", projectId);
        if (!projectId.isEmpty()) fetchProjectName();
        else setStatus("");
    }

    private static String queryParameter(String url, String name) {
        String query = URI.create(url).getRawQuery();
        if (query == null) return "";
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            String key = URLDecoder.decode(equals < 0 ? pair : pair.substring(0, equals), StandardCharsets.UTF_8);
            if (!key.equals(name)) continue;
            return equals < 0 ? "" : URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
        }
        return "";
    }

    /** Ask the server for the project's name so the tab is titled by name, not by id. */
    private void fetchProjectName() {
        int started = ++nameLookup;
        String id = projectId;
        String projectsUrl = subapp.serverUrl() + "/api/projects";
        Display display = getDisplay();
        log.trace("Reading the project list from {}", projectsUrl);
        HttpRequest request = HttpRequest.newBuilder(URI.create(projectsUrl)).timeout(HTTP_TIMEOUT).GET().build();
        HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> response.statusCode() == 200 ? projectName(response.body(), id) : null)
                .exceptionally(ex -> {
                    log.debug("Cannot read the project list from {}: {}", projectsUrl, ex.toString());
                    return null;
                })
                .thenAccept(name -> {
                    if (name == null || display.isDisposed()) return;
                    display.asyncExec(() -> {
                        if (isDisposed() || started != nameLookup || !id.equals(projectId)) return;
                        projectName = name;
                        setTabTitle(getTitle());
                        setStatus(name);
                    });
                });
    }

    /** The name of project {@code id} in a projects response, or null when absent or unreadable. */
    private static String projectName(String body, String id) {
        try {
            JsonNode projects = JSON.readTree(body).path("data").path("projects");
            for (JsonNode project : projects) {
                if (project.path("id").asText("").equals(id)) return project.path("name").asText("");
            }
        } catch (IOException ex) {
            log.debug("Invalid projects response: {}", ex.getMessage());
        }
        return null;
    }

    // =========================================================================
    // Frame behaviour
    // =========================================================================

    /**
     * Browser accelerators that would reload or print the page are blocked; editor keys pass
     * through because the page implements them itself. Returns false to block.
     */
    private boolean allowAcceleratorKey(int virtualKey, boolean ctrl, boolean shift, boolean alt) {
        if (virtualKey == 0x74 || virtualKey == 0x7B) return false;      // F5, F12
        return !(ctrl && !alt && virtualKey == 'P');                      // print
    }

    @Override
    public void handleCloseRequest() {
        dispose();
    }

    @Override
    public void onAppConfigChanged() {
        if (toolbar != null && !toolbar.isDisposed()) toolbar.updateFont(getApp().getAppFontDataCfg().toFontData());
    }

    private void setStatus(String text) {
        if (statusLabel == null || statusLabel.isDisposed()) return;
        statusLabel.setText(text);
        toolbar.requestLayout();
    }
}
