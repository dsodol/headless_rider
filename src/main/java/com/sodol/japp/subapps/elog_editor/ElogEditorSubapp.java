package com.sodol.japp.subapps.elog_editor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.dscw.mcp.generic.McpContext;
import com.sodol.headless_rider.elog.Analysis;
import com.sodol.headless_rider.elog.AssistResult;
import com.sodol.headless_rider.elog.CheckReport;
import com.sodol.headless_rider.elog.ElogFile;
import com.sodol.headless_rider.elog.ElogProjectRegistry;
import com.sodol.headless_rider.elog.ElogWebClient;
import com.sodol.headless_rider.elog.Project;
import com.sodol.infra.SandboxRegistry;
import com.sodol.japp.core.*;
import com.sodol.japp.core.cfg.DS_Label;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.japp.ui.ToolbarButton;
import com.sodol.japp.ui.options.CfgUI;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

/**
 * The Elog editor inside HeadlessRider. Documents, files, backups, projects and the MCP
 * guided-reading tools live here; everything that reads Elog (grammar, index, assistance, check)
 * is asked of ElogIdeWeb, the language service running as its own process on this machine.
 *
 * <p>Projects are registered here, in {@code ElogProjects.json} written by this subapp and read by
 * ElogIdeWeb, whose poll picks the file up when it changes. Status, file counts and index errors
 * come back through the status route, polled every two seconds along with the grammar revision:
 * when the service replaced its grammar every open editor is re-analyzed. When the service is
 * unreachable, editing and saving keep working; colouring stays as it was and the status bar says so.
 */
public class ElogEditorSubapp extends Subapp implements DS_SingleRowCfg, McpToolContributor {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int POLL_MS = 2000;
    public static final String DEFAULT_SERVER_URL = "http://127.0.0.1:9610";

    /** ElogIdeWeb, the language service: grammar, index, assistance and check live there. */
    @DS_ORM @DS_Label("ElogIdeWeb server URL") protected String serverUrl = DEFAULT_SERVER_URL;
    /**
     * Project registrations, written here and read by ElogIdeWeb (point its Options -> Projects file
     * at it). Empty means ElogProjects.json in this application's configuration directory.
     */
    @DS_ORM protected Path projectsFile;
    @DS_ORM protected int tabWidth = 4;
    /** Extra space between lines as a percentage of the font's line height. */
    @DS_ORM protected int lineSpacingPercent = 25;
    /** Pause after the last edit before the source is sent for analysis and recolored. */
    @DS_ORM protected int analysisDelayMs = 500;
    @DS_ORM protected boolean matchCaseSearch;
    @DS_ORM protected FontDataCfg editorFont = new FontDataCfg();
    @DS_ORM protected boolean fontLigatures;
    @DS_ORM protected String keywordColor = "#000080";
    @DS_ORM protected String predicateColor = "#660E7A";
    @DS_ORM protected String commentColor = "#667766";
    @DS_ORM protected String stringColor = "#067D17";
    @DS_ORM protected String numberColor = "#1750A5";
    @DS_ORM protected String operatorColor = "#505050";
    @DS_ORM protected String lastDirectory = "";
    /** Directory holding editor.html, editor_bridge.js and the CodeMirror files; ElogIdeWeb serves the same files for its page. */
    @DS_ORM protected String editorResourceDirectory = "data/elog_editor";

    private final ElogWebClient client = new ElogWebClient(this::serverUrl);
    private final Map<Path, ElogEditorFrame> openFiles = new LinkedHashMap<>();
    /** Project frames by project id. */
    private final Map<String, ElogProjectFrame> projectFrames = new LinkedHashMap<>();
    private final List<MenuItem> menuItems = new ArrayList<>();
    private final BiPredicate<Path, Integer> fileOpenHandler = this::openFromBrowser;
    private final Runnable pollTimer = this::poll;
    private final ElogProjectsFrame projectsFrame;
    private ToolbarButton toolbarButton;
    private boolean active;
    private List<Project> projects = List.of();
    private String projectConfigError = "";
    /** Bumped when the registrations change; assistance started before a change is dropped. */
    private int projectRevision;

    // ---- last known state of the language service, refreshed by the poll ----
    private boolean serverReachable;
    private String serverError = "ElogIdeWeb not contacted yet";
    private JsonNode serverStatus = JSON.createObjectNode();
    private List<ElogWebClient.EngineInfo> engines = List.of();
    private final Map<String, Long> grammarRevisions = new HashMap<>();
    private final Map<String, Long> indexRevisions = new HashMap<>();
    private boolean statusPending;

    public ElogEditorSubapp(App app) {
        super(app);
        editorFont.fromFontData(app.getDefaultMonospacedFontDataCfg().toFontData());
        projectsFrame = new ElogProjectsFrame(this);  // singleton, hidden in staging until shown
    }

    @Override
    public void initSubapp() {
        loadCfg(settingsPath());
        tabWidth = Math.max(1, Math.min(tabWidth, 16));
        if ("../elog_ide/data/elog_editor".equals(editorResourceDirectory)) {
            // The resources moved into this project on 2026-09-12; settings written before then still name the old place.
            editorResourceDirectory = "data/elog_editor";
            saveCfg(settingsPath());
            log.info("Editor resource directory setting moved to {}", editorResourceDirectory);
        }
        loadProjects();
        active = true;
        projectsFrame.refresh();
        Menu newMenu = app.getMenu().getNewMenu();
        addMenuItem(newMenu, "ElogEditor document", this::createNew);
        addMenuItem(newMenu, "Elog projects", this::showProjects);
        addMenuItem(app.getMenu().getFileMenu(), "Open in ElogEditor...", this::openDialog);
        addMenuItem(app.getMenu().getFileMenu(), "Reindex Elog projects", this::reindexProjects);
        addMenuItem(app.getMenu().getFileMenu(), "Reload Elog grammar", this::reloadGrammar);
        toolbarButton = app.getToolbar().getSubappsSection().addButton("EL", "ElogEditor: new document", this::createNew);
        app.getdefaultSubapp().getFileBrowserFrame().addFileOpenHandler(fileOpenHandler, ".elog");
        poll();
        log.info("ElogEditor initialized; language service at {}, projects in {}", serverUrl(), projectsPath());
    }

    private void addMenuItem(Menu menu, String label, Runnable action) {
        MenuItem item = new MenuItem(menu, SWT.PUSH);
        item.setText(label);
        item.setData(action);
        item.addListener(SWT.Selection, this::runMenuAction);
        menuItems.add(item);
    }

    private void runMenuAction(Event event) {
        ((Runnable) event.widget.getData()).run();
    }

    private Path settingsPath() {
        return app.getConfigDirectory().resolve("ElogEditor.json");
    }

    /** The server URL without a trailing slash, so routes can be appended. */
    String serverUrl() {
        String url = serverUrl == null ? "" : serverUrl.strip();
        if (url.isEmpty()) url = DEFAULT_SERVER_URL;
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        return url;
    }

    @Override
    public String getOptionsDlgTabName() { return "ElogEditor"; }

    @Override
    public String getMenuLabel() { return "ElogEditor"; }

    @Override
    public boolean canCreateNew() { return true; }

    @Override
    public void onOptionsDlgApply(CfgUI cfgUI) {
        String previousUrl = serverUrl();
        Path previousProjects = projectsPath();
        super.onOptionsDlgApply(cfgUI);
        tabWidth = Math.max(1, Math.min(tabWidth, 16));
        saveCfg(settingsPath());
        onAppConfigChanged();
        if (!previousProjects.equals(projectsPath())) {
            loadProjects();
            projectRevision++;
            for (ElogEditorFrame frame : editorFrames()) frame.updateStatus();
            for (ElogProjectFrame frame : projectFrames.values()) frame.projectsChanged();
            projectsFrame.refresh();
        }
        if (!previousUrl.equals(serverUrl())) {
            log.info("ElogIdeWeb URL changed to {}", serverUrl());
            serverReachable = false;
            serverError = "ElogIdeWeb not contacted yet";
            grammarRevisions.clear();
            indexRevisions.clear();
            refreshStatus();
        }
    }

    @Override
    public void saveSubapp() {
        saveCfg(settingsPath());
    }

    void setFontLigatures(boolean enabled) {
        fontLigatures = enabled;
        saveSubapp();
        onAppConfigChanged();
        log.debug("ElogEditor font ligatures: {}", enabled);
    }

    // =========================================================================
    // Polling the language service
    // =========================================================================

    private void poll() {
        if (!active || app.getDisplay().isDisposed()) return;
        app.getDisplay().timerExec(POLL_MS, pollTimer);
        for (ElogEditorFrame frame : editorFrames()) {
            frame.refreshSessions();
            if (frame.isMcpMode() || frame.getFrameState().isVisible()) frame.checkExternalChange();
        }
        refreshStatus();
    }

    /** Ask the service for its status; the answer is applied on the SWT thread. One request at a time. */
    private void refreshStatus() {
        if (statusPending || !active) return;
        statusPending = true;
        Display display = app.getDisplay();
        client.status().whenComplete((status, failure) -> {
            if (display.isDisposed()) return;
            display.asyncExec(() -> {
                statusPending = false;
                if (!active) return;
                if (failure != null) statusFailed(failure);
                else statusReceived(status);
            });
        });
    }

    private void statusReceived(JsonNode status) {
        boolean wasReachable = serverReachable;
        serverReachable = true;
        serverError = "";
        serverStatus = status;
        engines = ElogWebClient.engines(status);
        boolean grammarChanged = false;
        boolean indexChanged = false;
        for (ElogWebClient.EngineInfo engine : engines) {
            Long grammar = grammarRevisions.put(engine.version(), engine.grammarRevision());
            if (grammar == null || grammar != engine.grammarRevision()) grammarChanged = true;
            Long index = indexRevisions.put(engine.version(), engine.indexRevision());
            if (index == null || index != engine.indexRevision()) indexChanged = true;
        }
        if (!wasReachable) log.info("ElogIdeWeb reachable at {}: {} engine(s)", serverUrl(), engines.size());
        if (grammarChanged) {
            log.debug("ElogIdeWeb grammar revision changed; re-analyzing {} editor(s)", editorFrames().size());
            for (ElogEditorFrame frame : editorFrames()) frame.requestAnalysis();
        }
        if (grammarChanged || indexChanged || !wasReachable) {
            for (ElogEditorFrame frame : editorFrames()) frame.updateStatus();
            projectsFrame.refreshStatus();
        }
    }

    private void statusFailed(Throwable failure) {
        String message = client.describe(failure);
        boolean changed = serverReachable || !message.equals(serverError);
        serverReachable = false;
        serverError = message;
        if (!changed) return;
        log.warn("ElogIdeWeb status failed: {}", message);
        for (ElogEditorFrame frame : editorFrames()) frame.updateStatus();
        projectsFrame.refreshStatus();
    }

    /** A call other than the status poll failed: an unreachable service is noted at once, a refusal is not. */
    private void noteFailure(Throwable failure) {
        if (ElogWebClient.isUnreachable(failure)) statusFailed(failure);
    }

    // =========================================================================
    // What frames ask about the service and the projects
    // =========================================================================

    /** First line for status bars; further lines carry the error. */
    String grammarStatus() {
        if (!serverReachable) return serverError;
        ElogWebClient.EngineInfo engine = defaultEngine();
        return engine == null ? "No engine registered in ElogIdeWeb" : engine.grammarStatus();
    }

    /** Engine versions the service offers, default first; empty while unreachable. */
    List<ElogWebClient.EngineInfo> engines() { return engines; }

    private ElogWebClient.EngineInfo defaultEngine() {
        for (ElogWebClient.EngineInfo engine : engines) if (engine.isDefault()) return engine;
        return engines.isEmpty() ? null : engines.get(0);
    }

    /** The service's default syslib, shown by the project form; null when none or unreachable. */
    Path defaultSyslibDir() {
        String directory = serverStatus.path("defaultSyslib").asText("");
        return directory.isEmpty() ? null : Path.of(directory);
    }

    /** Projects as registered here; a null syslib means "use the service's default". */
    List<Project> projects() { return projects; }

    /** The registered project with this id, or null once it has been removed. */
    Project project(String id) {
        for (Project project : projects) if (project.id().equals(id)) return project;
        return null;
    }

    private JsonNode serverProject(String id) {
        for (JsonNode project : serverStatus.path("projects")) {
            if (project.path("id").asText("").equals(id)) return project;
        }
        return null;
    }

    String projectStatus(Project project) {
        if (!projectConfigError.isEmpty()) return projectConfigError;
        if (!serverReachable) return serverError;
        JsonNode node = serverProject(project.id());
        return node == null ? "Indexing…" : node.path("status").asText("");
    }

    String projectErrors(Project project) {
        JsonNode node = serverProject(project.id());
        if (node == null) return "";
        List<String> errors = new ArrayList<>();
        for (JsonNode error : node.path("errors")) errors.add(error.asText());
        return String.join("\n", errors);
    }

    /** The registrations with the service's default syslib filled in, so library files find their project. */
    private List<Project> effectiveProjects() {
        Path defaultSyslib = defaultSyslibDir();
        if (defaultSyslib == null) return projects;
        List<Project> result = new ArrayList<>();
        for (Project project : projects) result.add(project.syslib() == null ? project.withSyslib(defaultSyslib) : project);
        return List.copyOf(result);
    }

    String projectStatus(Path file, String preferredId) {
        Project project = Project.forFile(effectiveProjects(), file, preferredId);
        if (project == null) return "Standalone";
        return project.name() + " — " + projectStatus(project);
    }

    String contextProjectId(Path file, String preferredId) {
        Project project = Project.forFile(effectiveProjects(), file, preferredId);
        return project == null ? "" : project.id();
    }

    String projectConfigurationError() { return projectConfigError; }

    // =========================================================================
    // Language service calls; results are applied on the SWT thread under the frame's guards
    // =========================================================================

    /** Colouring of {@code source} for {@code frame}; applied only while the frame is still at {@code revision}. */
    void analyze(ElogEditorFrame frame, long revision, String source) {
        if (!active) return;
        Display display = app.getDisplay();
        client.analyze(frame.filePath, frame.assistanceProjectId(), source).whenComplete((analysis, failure) -> {
            if (display.isDisposed()) return;
            display.asyncExec(() -> {
                if (!active || frame.isDisposed() || frame.revision != revision) return;
                if (failure != null) {
                    noteFailure(failure);
                    frame.analysisFailed(client.describe(failure));
                } else {
                    frame.applyAnalysis(analysis);
                }
            });
        });
    }

    void requestAssistance(ElogEditorFrame frame, String kind, int offset, int requestId, int version) {
        if (!active) return;
        if (!serverReachable) {
            frame.receiveAssistance(requestId, version, AssistResult.empty(kind, offset, serverError));
            return;
        }
        long revision = frame.revision;
        Path path = frame.filePath;
        String preferred = frame.assistanceProjectId();
        int configuration = projectRevision;
        Display display = app.getDisplay();
        client.assist(path, frame.sourceText(), kind, offset, preferred, dirtyBuffers(frame)).whenComplete((result, failure) -> {
            if (display.isDisposed()) return;
            display.asyncExec(() -> {
                if (!active || frame.isDisposed() || frame.revision != revision || configuration != projectRevision
                        || !Objects.equals(path, frame.filePath)) return;
                if (failure != null) {
                    noteFailure(failure);
                    log.debug("Elog assistance failed for {}: {}", path, client.describe(failure));
                    frame.receiveAssistance(requestId, version,
                            AssistResult.empty(kind, offset, "Assistance failed: " + client.describe(failure)));
                } else {
                    frame.receiveAssistance(requestId, version, result);
                }
            });
        });
    }

    /** Unsaved texts of the other open documents, so resolution across files sees what was typed. */
    private Map<Path, String> dirtyBuffers(ElogEditorFrame except) {
        Map<Path, String> buffers = new LinkedHashMap<>();
        for (ElogEditorFrame editor : editorFrames()) {
            if (editor != except && editor.filePath != null && editor.isDirty()) buffers.put(editor.filePath, editor.sourceText());
        }
        return Map.copyOf(buffers);
    }

    /** Verify one editor document as typed; the report or the error arrives on the SWT thread. */
    void checkDocument(ElogEditorFrame frame, Consumer<CheckReport> onReport, Consumer<String> onError) {
        if (!active) return;
        if (frame.filePath == null) {
            onError.accept("Save the document first; ElogIdeWeb checks documents by path.");
            return;
        }
        deliver(client.checkDocument(frame.filePath, frame.sourceText(), frame.assistanceProjectId(), dirtyBuffers(frame)),
                onReport, onError);
    }

    /** Verify every file of a project with its own engine; the report or the error arrives on the SWT thread. */
    void checkProject(Project project, boolean includeSyslib, Consumer<CheckReport> onReport, Consumer<String> onError) {
        if (!active) return;
        deliver(client.checkProject(project.id(), includeSyslib, "", dirtyBuffers(null)), onReport, onError);
    }

    private void deliver(java.util.concurrent.CompletableFuture<CheckReport> call, Consumer<CheckReport> onReport,
                         Consumer<String> onError) {
        Display display = app.getDisplay();
        call.whenComplete((report, failure) -> {
            if (display.isDisposed()) return;
            display.asyncExec(() -> {
                if (!active) return;
                if (failure != null) {
                    noteFailure(failure);
                    onError.accept("Check failed: " + client.describe(failure));
                } else {
                    onReport.accept(report);
                }
            });
        });
    }

    /** Ask the service to re-read every project file. */
    void reindexProjects() {
        if (!active) return;
        Display display = app.getDisplay();
        client.reindex().whenComplete((result, failure) -> {
            if (display.isDisposed()) return;
            display.asyncExec(() -> {
                if (!active) return;
                if (failure != null) {
                    noteFailure(failure);
                    showError("Cannot reindex", client.describe(failure));
                } else {
                    log.info("ElogIdeWeb reindexed");
                    refreshStatus();
                }
            });
        });
    }

    /** Ask the service to rebuild its grammar; the poll re-analyzes the editors when the revision moved. */
    public void reloadGrammar() {
        if (!active) return;
        Display display = app.getDisplay();
        client.reloadGrammar().whenComplete((result, failure) -> {
            if (display.isDisposed()) return;
            display.asyncExec(() -> {
                if (!active) return;
                if (failure != null) {
                    noteFailure(failure);
                    showError("Cannot reload the grammar", client.describe(failure));
                } else {
                    log.info("ElogIdeWeb grammar reload: {}", result.path("grammarStatus").asText("").split("\n", 2)[0]);
                    refreshStatus();
                }
            });
        });
    }

    // =========================================================================
    // Projects: this application owns the file, ElogIdeWeb reads it
    // =========================================================================

    private Path projectsPath() {
        if (projectsFile != null && !projectsFile.toString().isBlank()) {
            return app.getWorkingDirectory().resolve(projectsFile).normalize();
        }
        return app.getConfigDirectory().resolve("ElogProjects.json");
    }

    private void loadProjects() {
        try {
            projects = ElogProjectRegistry.read(projectsPath());
            projectConfigError = "";
            log.info("Loaded {} Elog projects from {}", projects.size(), projectsPath());
        } catch (IOException | RuntimeException ex) {
            projectConfigError = "Cannot load Elog projects: " + ex.getMessage();
            log.error(projectConfigError, ex);
        }
    }

    void saveProjects(List<Project> replacement) throws IOException {
        if (!projectConfigError.isEmpty()) throw new IOException(projectConfigError);
        ElogProjectRegistry.write(projectsPath(), replacement);
        projects = List.copyOf(replacement);
        projectRevision++;
        for (ElogEditorFrame frame : editorFrames()) frame.updateStatus();
        for (ElogProjectFrame frame : projectFrames.values()) frame.projectsChanged();
        projectsFrame.refresh();
        log.info("Elog projects written to {} ({} projects); ElogIdeWeb picks the file up on its next poll",
                projectsPath(), projects.size());
    }

    /** Store {@code project}, replacing the registration with the same id or adding it; false when refused. */
    boolean saveProject(Project project) {
        List<Project> replacement = new ArrayList<>();
        boolean replaced = false;
        for (Project existing : projects) {
            if (existing.id().equals(project.id())) {
                replacement.add(project);
                replaced = true;
            } else replacement.add(existing);
        }
        if (!replaced) replacement.add(project);
        try {
            saveProjects(replacement);
            return true;
        } catch (IOException | RuntimeException ex) {
            showError("Cannot save Elog project", ex.getMessage());
            projectsFrame.refresh();
            return false;
        }
    }

    ElogProjectsFrame showProjects() {
        projectsFrame.refresh();
        app.showAndActivateFrame(projectsFrame);
        return projectsFrame;
    }

    /** Show the project's frame, creating it on first use, on the given tab (0 properties, 1 check). */
    ElogProjectFrame openProject(Project project, int tab) {
        ElogProjectFrame frame = projectFrames.get(project.id());
        if (frame == null || frame.isDisposed()) {
            frame = new ElogProjectFrame(this, project.id());
            frame.createContent();
            projectFrames.put(project.id(), frame);
            app.route(frame, frame.getDefaultPanel());
        }
        frame.selectTab(tab);
        app.showAndActivateFrame(frame);
        return frame;
    }

    // =========================================================================
    // Documents
    // =========================================================================

    public ElogEditorFrame createNew() {
        return createFrame(null, ElogFile.empty());
    }

    private ElogEditorFrame createFrame(Path path, ElogFile.Contents contents) {
        ElogEditorFrame frame = new ElogEditorFrame(this, path, contents);
        frame.createContent();
        if (path != null) openFiles.put(path, frame);
        app.route(frame, frame.getDefaultPanel());
        app.showAndActivateFrame(frame);
        frame.focusEditor();
        return frame;
    }

    /** Open {@code path} with the context of {@code projectId}, for files shared between projects. */
    public ElogEditorFrame openFile(Path path, String projectId) {
        ElogEditorFrame frame = openFile(path);
        if (frame != null) frame.setAssistanceProjectId(projectId);
        return frame;
    }

    public ElogEditorFrame openFile(Path path) {
        try {
            Path canonical = ElogFile.canonicalPath(path);
            ElogEditorFrame existing = openFiles.get(canonical);
            if (existing != null) {
                app.showAndActivateFrame(existing);
                existing.focusEditor();
                return existing;
            }
            ElogFile.Contents contents = ElogFile.read(canonical);
            rememberDirectory(canonical.getParent());
            return createFrame(canonical, contents);
        } catch (IOException ex) {
            log.error("Cannot open Elog file {}", path, ex);
            showError("Cannot open file", path + "\n\n" + ex.getMessage());
            return null;
        }
    }

    public void openDialog() {
        FileDialog dialog = new FileDialog(app.getShell(), SWT.OPEN);
        dialog.setText("Open in ElogEditor");
        dialog.setFilterExtensions(new String[]{"*.elog", "*.*"});
        dialog.setFilterNames(new String[]{"Elog documents (*.elog)", "All files"});
        if (!lastDirectory.isEmpty()) dialog.setFilterPath(lastDirectory);
        String path = dialog.open();
        if (path != null) openFile(Path.of(path));
    }

    /** What an open request found: the canonical path, whether the tab already existed, and the buffer's line count. */
    record OpenResult(Path path, boolean alreadyOpen, int lineCount) {}

    /**
     * Open {@code path}, with {@code projectId} context when given, and place the caret at the 1-based
     * line and column (line 0 keeps the current position). Used by the check-report links; null when
     * the file cannot be read, which openFile has already reported.
     */
    OpenResult openAt(Path path, int line, int column, String projectId) {
        Path canonical;
        try {
            canonical = ElogFile.canonicalPath(path);
        } catch (IOException ex) {
            log.error("Cannot resolve Elog file {}", path, ex);
            return null;
        }
        boolean alreadyOpen = openFiles.containsKey(canonical);
        ElogEditorFrame frame = projectId == null ? openFile(canonical) : openFile(canonical, projectId);
        if (frame == null) return null;
        if (line > 0) frame.goTo(line, column);
        return new OpenResult(canonical, alreadyOpen, frame.lineCount());
    }

    private boolean openFromBrowser(Path path, Integer line) {
        if (!isElogFile(path) || !Files.isRegularFile(path)) return false;
        ElogEditorFrame frame = openFile(path);
        if (frame == null) return true; // openFile has already reported the read failure.
        if (line > 0) frame.goToLine(line);
        return true;
    }

    public static boolean isElogFile(Path path) {
        return path != null && path.getFileName() != null
                && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".elog");
    }

    void rememberDirectory(Path directory) {
        lastDirectory = directory.toString();
        saveCfg(settingsPath());
    }

    ElogEditorFrame findOpen(Path path) { return openFiles.get(path); }

    /** Editor web resources (editor.html and friends). The configured directory is relative to the working directory. */
    Path editorResources() {
        Path configured = app.getWorkingDirectory().resolve(editorResourceDirectory).normalize();
        if (!Files.exists(configured.resolve("editor.html"))) {
            log.warn("ElogEditor resources not found in {}", configured);
        }
        return configured;
    }

    void pathChanged(ElogEditorFrame frame, Path oldPath, Path newPath) {
        if (oldPath != null) openFiles.remove(oldPath);
        openFiles.put(newPath, frame);
        rememberDirectory(newPath.getParent());
    }

    public void saveAll() {
        for (ElogEditorFrame frame : editorFrames()) {
            if ((frame.isDirty() || frame.filePath == null) && !frame.saveDocument()) return;
        }
    }

    List<ElogEditorFrame> editorFrames() {
        List<ElogEditorFrame> editors = new ArrayList<>();
        for (ContentFrame frame : frames) {
            if (frame instanceof ElogEditorFrame editor && !editor.isDisposed()) editors.add(editor);
        }
        return editors;
    }

    @Override
    public ContentFrame getOrCreateFrame(String className, ObjectNode suffix) {
        if (className.equals(ElogProjectsFrame.class.getName())) return super.getOrCreateFrame(className, suffix);
        if (className.equals(ElogProjectFrame.class.getName())) {
            String id = suffix == null ? "" : suffix.path("projectId").asText("");
            for (Project project : projects) {
                if (project.id().equals(id)) return openProject(project, suffix.path("selectedTab").asInt(0));
            }
            return null;
        }
        if (!className.equals(ElogEditorFrame.class.getName()) || suffix == null
                || !suffix.hasNonNull("filePath")) return null;
        ElogEditorFrame frame = openFile(Path.of(suffix.get("filePath").asText()));
        if (frame != null) frame.restorePosition(suffix.path("caretOffset").asInt(),
                suffix.path("topLine").asInt());
        return frame;
    }

    @Override
    public void onFrameClosed(ContentFrame frame) {
        frames.remove(frame);
        openFiles.values().remove(frame);
        projectFrames.values().remove(frame);
    }

    // =========================================================================
    // MCP guided reading
    // =========================================================================

    /** Guided-reading tools for the chat session a hosting subapp (HeadlessRider, Codex UI) has just created. */
    @Override
    public void registerMcpTools(McpContext context, SandboxRegistry registry, String sessionId) {
        ElogHighlightRowTool.register(context, registry, app, sessionId);
    }

    List<McpSessionProvider.Session> collaborationSessions() {
        List<McpSessionProvider.Session> sessions = new ArrayList<>();
        for (McpSessionProvider provider : app.findSubapps(McpSessionProvider.class)) {
            sessions.addAll(provider.listMcpSessions());
        }
        sessions.sort(Comparator.comparing(McpSessionProvider.Session::label)
                .thenComparing(McpSessionProvider.Session::id));
        return sessions;
    }

    /** Read-only snapshot of open editors assigned to a live caller. Called on the SWT thread. */
    List<ElogEditorFrame> guidedReadingEditors(String sessionId) {
        if (!active || sessionId == null) return List.of();
        boolean sessionOpen = false;
        for (McpSessionProvider.Session session : collaborationSessions()) {
            if (session.id().equals(sessionId)) {
                sessionOpen = true;
                break;
            }
        }
        if (!sessionOpen) return List.of();
        List<ElogEditorFrame> eligible = new ArrayList<>();
        for (ElogEditorFrame frame : openFiles.values()) {
            if (frame.allowsGuidedReading(sessionId)) eligible.add(frame);
        }
        return List.copyOf(eligible);
    }

    /** Snapshot captured after applying a highlight; clearing it produces a null rowText. */
    public record HighlightResult(int lineCount, String rowText) {}

    /** Called on the SWT thread by the session-bound MCP tool. */
    public HighlightResult highlightRow(Path path, String sessionId, Integer row, boolean reveal) throws IOException {
        ElogEditorFrame frame = findOpen(ElogFile.canonicalPath(path));
        if (frame == null || frame.isDisposed()) {
            throw new IllegalStateException("File is not open in ElogEditor: " + path);
        }
        return frame.highlightRow(sessionId, row, reveal);
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    void showError(String title, String message) {
        MessageBox dialog = new MessageBox(app.getShell(), SWT.ICON_ERROR | SWT.OK);
        dialog.setText(title);
        dialog.setMessage(message);
        dialog.open();
    }

    @Override
    public void stopSubapp() {
        active = false;
        app.getDisplay().timerExec(-1, pollTimer);
        app.getdefaultSubapp().getFileBrowserFrame().removeFileOpenHandler(fileOpenHandler);
        for (ContentFrame frame : new ArrayList<>(frames)) frame.close();
        openFiles.clear();
        for (MenuItem item : menuItems) item.dispose();
        menuItems.clear();
        if (toolbarButton != null && !toolbarButton.isDisposed()) toolbarButton.dispose();
        app.getToolbar().layout(true);
        saveCfg(settingsPath());
        log.info("ElogEditor stopped");
    }
}
