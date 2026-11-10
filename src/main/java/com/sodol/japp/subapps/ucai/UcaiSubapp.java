package com.sodol.japp.subapps.ucai;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.core.App;
import com.sodol.japp.core.PanelName;
import com.sodol.ucai.codex.CodexConfig;
import com.sodol.ucai.codex.CodexImports;
import com.sodol.ucai.codex.CodexStore;
import com.sodol.ucai.session.SessionConfig;
import com.sodol.ucai.session.AgentType;
import com.sodol.ucai.claude.ClaudeConfig;
import com.sodol.ucai.session.SessionStore;
import org.eclipse.swt.widgets.*;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.layout.GridData;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import com.sodol.japp.core.ContentFrame;
import com.sodol.japp.core.Subapp;
import com.sodol.japp.core.cfg.DS_Label;
import com.sodol.japp.core.cfg.DS_No_UI_Gen;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.ucai.project.PromptType;
import com.sodol.ucai.db.DatabaseSettings;
import com.sodol.ucai.db.UcaiDatabase;
import com.sodol.ucai.project.Project;
import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.project.ProjectStore;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.swt.widgets.MessageBox;
import org.eclipse.swt.widgets.Shell;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/** Owns the project tree, modal editors and background PostgreSQL operations. */
public class UcaiSubapp extends Subapp implements DS_SingleRowCfg, com.sodol.japp.core.McpSessionProvider {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    @DS_ORM @DS_Label("PostgreSQL URL")
    protected String databaseUrl = DatabaseSettings.DEFAULTS.url();
    @DS_ORM @DS_Label("PostgreSQL user")
    protected String databaseUser = DatabaseSettings.DEFAULTS.user();
    @DS_ORM @DS_Label("PostgreSQL password")
    protected String databasePassword = DatabaseSettings.DEFAULTS.password();

    @DS_ORM @DS_Label("Agent home directories (applied on next connection)")
    protected com.sodol.ucai.session.AgentHomes agentHomes = new com.sodol.ucai.session.AgentHomes();

    public com.sodol.ucai.session.AgentHomes agentHomes() { return agentHomes; }

    // Read by Claude agents on their control thread when they connect; the HTTP API reads the saved value.
    @DS_ORM @DS_Label("Use Claude channel server (hr-channel; applied on next connection)")
    protected volatile boolean claudeChannelServer = com.sodol.ucai.session.UcaiSavedOptions.DEFAULT_CLAUDE_CHANNEL_SERVER;

    public boolean claudeChannelServer() { return claudeChannelServer; }

    // Off unless chosen: it opens a token-protected loopback port. Read-only, so it never starts an agent
    // beside a session tab. It takes any free port; clients read the address from the discovery file.
    @DS_ORM @DS_Label("Serve read-only HTTP API (address in data_runtime/http-api-app.json)")
    protected boolean httpApi = false;

    // Last native model listing per agent. Models retire on published dates, so a built-in list
    // goes stale; this keeps the real catalogue in the pickers without a native call on open.
    @DS_ORM @DS_No_UI_Gen protected String codexModelCatalogue = "";
    @DS_ORM @DS_No_UI_Gen protected String claudeModelCatalogue = "";
    @DS_ORM @DS_No_UI_Gen protected String qwenModelCatalogue = "";
    @DS_ORM @DS_No_UI_Gen protected String anthropicModelCatalogue = "";

    /** The saved catalogue, or the built-in seed when nothing has been read yet. */
    public java.util.List<com.sodol.ucai.session.AgentModels.Choice> modelCatalogue(AgentType type) {
        // Both Codex agents run the same CLI against the same account, so they share one catalogue.
        String saved = switch (type) {
            case CODEX, CODEX_TERMINAL -> codexModelCatalogue;
            case CLAUDE -> claudeModelCatalogue;
            case ANTHROPIC -> anthropicModelCatalogue;
            case QWEN -> qwenModelCatalogue;
        };
        if (saved == null || saved.isBlank()) return com.sodol.ucai.session.AgentModels.fallback(type);
        try {
            return com.sodol.ucai.session.AgentModels.parse(type,
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(saved));
        } catch (Exception error) {
            log.debug("Discarding unreadable {} model catalogue", type, error);
            return com.sodol.ucai.session.AgentModels.fallback(type);
        }
    }

    // Catalogues read since this run started, by the agent that owns the saved list. A saved list
    // goes stale when a model ships, so each is read again once per run, whenever an agent is up.
    private final java.util.Set<AgentType> cataloguesRead = java.util.EnumSet.noneOf(AgentType.class);

    /** The agent whose saved catalogue this agent uses; both Codex agents share one. */
    static AgentType catalogueOwner(AgentType type) {
        return type == AgentType.CODEX_TERMINAL ? AgentType.CODEX : type;
    }

    /** Whether this agent's catalogue was read since the app started. UI thread. */
    public boolean modelCatalogueRead(AgentType type) { return cataloguesRead.contains(catalogueOwner(type)); }

    /** UI thread. */
    public void saveModelCatalogue(AgentType type, com.fasterxml.jackson.databind.JsonNode response) {
        String json = response == null ? "" : response.toString();
        switch (type) {
            case CODEX, CODEX_TERMINAL -> codexModelCatalogue = json;
            case CLAUDE -> claudeModelCatalogue = json;
            case ANTHROPIC -> anthropicModelCatalogue = json;
            case QWEN -> qwenModelCatalogue = json;
        }
        cataloguesRead.add(catalogueOwner(type));
        saveCfg();
        // Open tabs loaded their picker when they opened; a Refresh elsewhere would not reach them.
        for (SessionChatFrame frame : new ArrayList<>(sessionFrames.values())) frame.modelCatalogueChanged(type);
    }

    @DS_ORM @DS_Label("Qwen API (key file: .qwen_api_key in the cloud storage directory)")
    protected com.sodol.ucai.qwen.QwenSettings qwen = new com.sodol.ucai.qwen.QwenSettings();

    /** Endpoints from Options; the key file lives in japp's cloud storage directory. */
    public com.sodol.ucai.qwen.QwenSettings qwenSettings() {
        qwen.cloudStorageDirectory = Path.of(app.getCloudStoragePath());
        return qwen;
    }

    @DS_ORM @DS_Label("Anthropic API (key file: .anthropic_api_key in the cloud storage directory)")
    protected com.sodol.ucai.anthropic.AnthropicSettings anthropic = new com.sodol.ucai.anthropic.AnthropicSettings();

    public com.sodol.ucai.anthropic.AnthropicSettings anthropicSettings() {
        anthropic.cloudStorageDirectory = Path.of(app.getCloudStoragePath());
        return anthropic;
    }

    protected ProjectsFrame projectsFrame;
    protected ProjectPropertiesDialog projectDialog;
    private SessionSettingsDialog newSessionDialog;
    private CodexImportDialog importDialog;
    private MenuItem newSessionMenuItem;
    private List<com.sodol.ucai.session.Session> sessions = List.of();
    private final Map<UUID, SessionChatFrame> sessionFrames = new LinkedHashMap<>();
    private MenuItem newProjectMenuItem;
    private MenuItem promptLibrariesMenuItem;
    private ProjectCatalog catalog = ProjectCatalog.empty();
    private DatabaseSettings loadedSettings;
    private ExecutorService worker;
    // Starts and stops the HTTP API in order; httpServer is only touched on this thread.
    private ExecutorService httpHost;
    private com.sodol.ucai.http.UcaiHttpServer httpServer;
    private boolean busy;
    private boolean refreshRequired;
    private volatile boolean stopped;
    private PromptLibrariesDialog.Draft pendingSystemPrompts;
    private PromptLibrariesDialog.Draft pendingInitialPrompts;
    private long pendingPromptRevision;

    public UcaiSubapp(App app) {
        super(app);
    }

    @Override public void initSubapp() {
        loadCfg();
        worker = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override public Thread newThread(Runnable work) {
                Thread thread = new Thread(work, "ucai-project-database");
                thread.setDaemon(true);
                return thread;
            }
        });
        // ContentFrame registers itself in staging. japp owns showing and restoring pinned tabs.
        projectsFrame = new ProjectsFrame(this);
        newProjectMenuItem = new MenuItem(app.getMenu().getNewMenu(), SWT.PUSH);
        newProjectMenuItem.setText("UCAI &Project...");
        newProjectMenuItem.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { createProject(null); }
        });
        newSessionMenuItem = new MenuItem(app.getMenu().getNewMenu(), SWT.PUSH);
        newSessionMenuItem.setText("UCAI &Session...");
        newSessionMenuItem.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { newSession(projectsFrame.selectedProject()); }
        });
        promptLibrariesMenuItem = new MenuItem(app.getMenu().getFileMenu(), SWT.PUSH);
        promptLibrariesMenuItem.setText("UCAI Prompt Libraries...");
        promptLibrariesMenuItem.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { editPromptLibraries(); }
        });
        httpHost = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override public Thread newThread(Runnable work) {
                Thread thread = new Thread(work, "ucai-http-host");
                thread.setDaemon(true);
                return thread;
            }
        });
        if (httpApi) restartHttpApi();
    }

    @Override public void onOptionsDlgApply(com.sodol.japp.ui.options.CfgUI cfgUI) {
        boolean served = httpApi;
        DatabaseSettings before = getDatabaseSettings();
        super.onOptionsDlgApply(cfgUI);
        if (httpApi != served || (httpApi && !before.equals(getDatabaseSettings()))) restartHttpApi();
    }

    private Path httpDiscoveryFile() {
        return app.getWorkingDirectory().resolve("data_runtime/http-api-app.json");
    }

    /** Stops any running HTTP API, then starts one when the option is on. The database work runs off the UI thread. */
    private void restartHttpApi() {
        final boolean serve = httpApi;
        final DatabaseSettings settings = getDatabaseSettings();
        final Path workingDirectory = app.getWorkingDirectory();
        final com.sodol.ucai.qwen.QwenSettings qwenSettings = qwenSettings();
        final com.sodol.ucai.anthropic.AnthropicSettings anthropicSettings = anthropicSettings();
        final Display display = app.getDisplay();
        httpHost.submit(new Runnable() {
            @Override public void run() {
                stopHttpApi();
                if (!serve) return;
                try {
                    ProjectStore store = createProjectStore(settings);
                    store.initialize();
                    Path tokenFile = com.sodol.ucai.http.UcaiHttpApi.defaultTokenFile(workingDirectory);
                    String token = com.sodol.ucai.http.UcaiHttpApi.token(tokenFile);
                    httpServer = new com.sodol.ucai.http.UcaiHttpServer(store, workingDirectory, 0, token,
                            null, null, qwenSettings, anthropicSettings, true);
                    httpServer.start();
                    // Replaces a file a crashed run left behind; its pid tells a client whether it is current.
                    java.nio.file.Files.writeString(httpDiscoveryFile(),
                            com.sodol.ucai.http.UcaiHttpApi.discovery(httpServer.url(), tokenFile, store.schema()));
                    log.info("UCAI HTTP API (read-only): {}", httpServer.url());
                } catch (final Exception error) {
                    log.error("Could not start the UCAI HTTP API", error);
                    stopHttpApi();
                    if (stopped || display.isDisposed()) return;
                    display.asyncExec(new Runnable() {
                        @Override public void run() {
                            if (!stopped) showError(new IllegalStateException("Could not start the UCAI HTTP API: "
                                    + error.getMessage(), error));
                        }
                    });
                }
            }
        });
    }

    /** Runs on httpHost. */
    private void stopHttpApi() {
        if (httpServer == null) return;
        try { httpServer.close(); }
        catch (Exception error) { log.warn("UCAI HTTP API did not stop cleanly", error); }
        httpServer = null;
        try { java.nio.file.Files.deleteIfExists(httpDiscoveryFile()); }
        catch (java.io.IOException error) { log.warn("Could not remove {}", httpDiscoveryFile(), error); }
        log.info("UCAI HTTP API stopped");
    }

    public DatabaseSettings getDatabaseSettings() {
        return new DatabaseSettings(databaseUrl, databaseUser, databasePassword);
    }

    protected ProjectStore createProjectStore(DatabaseSettings settings) {
        return new ProjectStore(new UcaiDatabase(settings));
    }

    @Override public List<com.sodol.japp.core.McpSessionProvider.Session> listMcpSessions() {
        List<com.sodol.japp.core.McpSessionProvider.Session> result = new ArrayList<>();
        for (SessionChatFrame frame : sessionFrames.values()) {
            if (!frame.isDisposed() && frame.providesMcp())
                result.add(new com.sodol.japp.core.McpSessionProvider.Session("ucai:" + frame.id(), frame.getTitle(), frame));
        }
        return result;
    }

    public ProjectCatalog catalog() { return catalog; }
    public boolean isBusy() { return busy; }

    /** Loading starts when the tree is shown or a project command is invoked. */
    public void ensureLoaded(final Runnable action) {
        if (busy || stopped) return;
        if (catalog.promptRevision != 0 && !refreshRequired) {
            if (!getDatabaseSettings().equals(loadedSettings)) {
                showError(new IllegalStateException("Refresh projects after changing PostgreSQL settings."));
                return;
            }
            if (action != null) action.run();
            return;
        }
        loadProjects(action);
    }

    public void refresh() {
        if (loadedSettings != null && !loadedSettings.equals(getDatabaseSettings()) && !sessionFrames.isEmpty()) {
            showError(new IllegalStateException("Close the session tabs before switching PostgreSQL connections."));
            return;
        }
        if (busy || stopped || !discardPendingPrompts()) return;
        loadProjects(null);
    }

    private void loadProjects(final Runnable afterLoad) {
        execute("Loading projects", true, new DatabaseWork() {
            @Override public void run(ProjectStore store) throws Exception { store.initialize(); }
        }, afterLoad);
    }

    public void createProject(final UUID parentId) {
        ensureLoaded(new Runnable() {
            @Override public void run() {
                Project project = new Project();
                project.parentId = parentId;
                showProjectDialog(project, 0);
            }
        });
    }

    /** tab -1 restores the last properties tab; context commands can open a specific section. */
    public void editProject(final UUID id, final int tab) {
        if (id == null) return;
        ensureLoaded(new Runnable() {
            @Override public void run() {
                Project project = catalog.projects.get(id);
                if (project != null) showProjectDialog(project, tab);
            }
        });
    }

    private void showProjectDialog(Project project, int tab) {
        if (projectDialog != null && !projectDialog.isDisposed()) {
            projectDialog.getShell().forceActive();
            return;
        }
        projectDialog = new ProjectPropertiesDialog(this, project, catalog, tab);
        projectDialog.open();
    }

    public void projectDialogClosed(ProjectPropertiesDialog dialog) {
        if (projectDialog == dialog) projectDialog = null;
    }

    public void saveProject(final ProjectPropertiesDialog editor) {
        if (busy || editor.isDisposed()) return;
        final Project draft;
        final Map<String, String> renames;
        final Map<String, String> systemRenames;
        try {
            draft = editor.readProject();
            draft.normalize();
            renames = editor.initialPromptRenames();
            systemRenames = editor.systemPromptRenames();
        } catch (Exception error) {
            showError(error);
            return;
        }
        execute("Saving project", false, new DatabaseWork() {
            @Override public void run(ProjectStore store) throws Exception { store.save(draft, systemRenames, renames, java.util.Set.of()); }
        }, new Runnable() {
            @Override public void run() {
                projectsFrame.select(draft.id);
                editor.saved();
            }
        });
    }

    public void archiveProject(final UUID id) {
        if (busy) return;
        final Project project = catalog.projects.get(id);
        if (project == null) return;
        final boolean archive = !catalog.isArchived(project.id);
        String message = archive
                ? "Archive '" + project.name + "' and hide its subprojects from the active view?"
                : "Restore '" + project.name + "'?";
        if (confirm(archive ? "Archive Project" : "Restore Project", message, SWT.YES | SWT.NO) != SWT.YES) return;
        execute(archive ? "Archiving project" : "Restoring project", false, new DatabaseWork() {
            @Override public void run(ProjectStore store) throws Exception {
                store.archive(project.id, project.revision, archive);
            }
        }, null);
    }

    public void deleteProject(final UUID id) {
        if (busy) return;
        final Project project = catalog.projects.get(id);
        if (project == null) return;
        for (com.sodol.ucai.session.Session session : sessions) {
            if (id.equals(session.projectId())) {
                showError(new IllegalStateException("Project '" + project.name + "' contains sessions. "
                        + "Use Delete Session on those sessions first, or Archive Project to keep their history."));
                return;
            }
        }
        if (confirm("Delete Project", "Permanently delete the settings for '" + project.name
                + "'?\n\nIts directories and files will stay on disk.\nMove or delete any subprojects first.",
                SWT.YES | SWT.NO) != SWT.YES) return;
        execute("Deleting project", false, new DatabaseWork() {
            @Override public void run(ProjectStore store) throws Exception { store.delete(project.id, project.revision); }
        }, new Runnable() {
            @Override public void run() { projectsFrame.select(project.parentId); }
        });
    }

    public void editPromptLibraries() {
        ensureLoaded(new Runnable() {
            @Override public void run() {
                PromptLibrariesDialog dialog = new PromptLibrariesDialog(app.getShell(), "Global UCAI Prompt Libraries",
                        pendingSystemPrompts == null ? new PromptLibrariesDialog.Draft(catalog.systemPrompts) : pendingSystemPrompts,
                        pendingInitialPrompts == null ? new PromptLibrariesDialog.Draft(catalog.initialPrompts) : pendingInitialPrompts);
                if (!dialog.open()) return;
                if (pendingSystemPrompts == null) pendingPromptRevision = catalog.promptRevision;
                pendingSystemPrompts = dialog.draft(PromptType.SYSTEM);
                pendingInitialPrompts = dialog.draft(PromptType.INITIAL);
                final PromptLibrariesDialog.Draft systems = pendingSystemPrompts.copy();
                final PromptLibrariesDialog.Draft initials = pendingInitialPrompts.copy();
                final long revision = pendingPromptRevision;
                execute("Saving global prompt libraries", false, new DatabaseWork() {
                    @Override public void run(ProjectStore store) throws Exception {
                        store.savePromptLibraries(systems.values(), systems.renames(), initials.values(), initials.renames(), revision);
                    }
                }, new Runnable() {
                    @Override public void run() {
                        pendingSystemPrompts = null;
                        pendingInitialPrompts = null;
                    }
                });
            }
        });
    }

    private boolean discardPendingPrompts() {
        if (pendingSystemPrompts == null) return true;
        if (confirm("Unsaved Prompt Libraries", "The global prompt libraries could not be saved.\n\n"
                + "Discard those library edits? Choose No to keep them and reopen UCAI Prompt Libraries to retry.",
                SWT.YES | SWT.NO) != SWT.YES) return false;
        pendingSystemPrompts = null;
        pendingInitialPrompts = null;
        return true;
    }

    private void setBusy(boolean value) {
        busy = value;
        projectsFrame.setBusy(value);
        if (projectDialog != null) projectDialog.setBusy(value);
        newProjectMenuItem.setEnabled(!value);
        newSessionMenuItem.setEnabled(!value);
        if (newSessionDialog != null && !newSessionDialog.isDisposed()) newSessionDialog.setBusy(value);
        if (importDialog != null && !importDialog.isDisposed()) importDialog.setBusy(value);
        promptLibrariesMenuItem.setEnabled(!value);
    }

    private void execute(final String label, final boolean loading, final DatabaseWork work, final Runnable success) {
        final DatabaseSettings settings = getDatabaseSettings();
        if (!loading && refreshRequired) {
            showError(new IllegalStateException("The previous change was saved, but refreshing the view failed. Refresh projects before making another change."));
            return;
        }
        if (!loading && !settings.equals(loadedSettings)) {
            showError(new IllegalStateException("Refresh projects after changing PostgreSQL settings."));
            return;
        }
        final Display display = app.getDisplay();
        setBusy(true);
        worker.submit(new Runnable() {
            @Override public void run() {
                boolean workCompleted = false;
                try {
                    ProjectStore store = createProjectStore(settings);
                    work.run(store);
                    workCompleted = true;
                    final ProjectCatalog updated = store.load();
                    final List<com.sodol.ucai.session.Session> updatedSessions = new SessionStore(store.database(), store.schema()).list();
                    if (stopped || display.isDisposed()) return;
                    display.asyncExec(new Runnable() {
                        @Override public void run() {
                            if (stopped) return;
                            catalog = updated;
                            sessions = updatedSessions;
                            loadedSettings = settings;
                            refreshRequired = false;
                            setBusy(false);
                            projectsFrame.showCatalog(catalog);
                            for (com.sodol.ucai.session.Session session : sessions) {
                                SessionChatFrame frame = sessionFrames.get(session.id());
                                if (frame != null && !frame.isDisposed()) frame.metadata(session);
                            }
                            if (success != null) success.run();
                        }
                    });
                } catch (final Exception error) {
                    final boolean committed = workCompleted && !loading;
                    log.error(committed ? "Project change saved, but refresh failed: " + label : "Project operation failed: " + label, error);
                    if (stopped || display.isDisposed()) return;
                    display.asyncExec(new Runnable() {
                        @Override public void run() {
                            if (stopped) return;
                            setBusy(false);
                            if (committed) {
                                refreshRequired = true;
                                if (success != null) success.run();
                                showError(new IllegalStateException("The change was saved, but refreshing the project view failed. "
                                        + "Use Refresh to reload it; do not repeat the change.\n\n" + error.getMessage(), error));
                            } else showError(error);
                        }
                    });
                }
            }
        });
    }

    public void showError(Throwable error) {
        Shell parent = app.getDisplay().getActiveShell();
        if (parent == null || parent.isDisposed()) parent = app.getShell();
        MessageBox box = new MessageBox(parent, SWT.ICON_ERROR | SWT.OK);
        box.setText("UCAI");
        box.setMessage(error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
        box.open();
    }

    public int confirm(String title, String message, int buttons) {
        MessageBox box = new MessageBox(app.getShell(), SWT.ICON_QUESTION | buttons);
        box.setText(title);
        box.setMessage(message);
        return box.open();
    }

    public boolean canCloseProjectManagement() {
        if (busy) {
            confirm("UCAI", "Wait for the database operation to finish before closing UCAI.", SWT.OK);
            return false;
        }
        if (projectDialog != null && !projectDialog.isDisposed()) {
            projectDialog.getShell().forceActive();
            return false;
        }
        if (newSessionDialog != null && !newSessionDialog.isDisposed()) {
            newSessionDialog.getShell().forceActive();
            return false;
        }
        if (importDialog != null && !importDialog.isDisposed()) {
            importDialog.getShell().forceActive();
            return false;
        }
        return discardPendingPrompts();
    }

    @Override public boolean canStopSubapp() {
        if (!canCloseProjectManagement()) return false;
        if (!sessionFrames.isEmpty()) {
            showError(new IllegalStateException("Close the session tabs before disabling UCAI."));
            return false;
        }
        return true;
    }

    @Override public void saveSubapp() {
        saveCfg();
        if (projectsFrame != null && !projectsFrame.isDisposed()) projectsFrame.saveViewState();
    }

    @Override public void stopSubapp() {
        stopped = true;
        saveSubapp();
        if (worker != null) worker.shutdownNow();
        if (httpHost != null) {
            // Not waited for, so exit stays immediate; the daemon thread stops the server if the JVM lets it.
            httpHost.submit(new Runnable() {
                @Override public void run() { stopHttpApi(); }
            });
            httpHost.shutdown();
        }
        if (projectDialog != null && !projectDialog.isDisposed()) projectDialog.getShell().dispose();
        if (importDialog != null && !importDialog.isDisposed()) importDialog.getShell().dispose();
        if (newSessionMenuItem != null && !newSessionMenuItem.isDisposed()) newSessionMenuItem.dispose();
        if (newSessionDialog != null && !newSessionDialog.isDisposed()) newSessionDialog.getShell().dispose();
        if (newProjectMenuItem != null && !newProjectMenuItem.isDisposed()) newProjectMenuItem.dispose();
        if (promptLibrariesMenuItem != null && !promptLibrariesMenuItem.isDisposed()) promptLibrariesMenuItem.dispose();
        for (ContentFrame frame : new ArrayList<>(frames)) {
            app.removeFrame(frame);
            if (!frame.isDisposed()) frame.dispose();
        }
        frames.clear();
        singletonFrames.clear();
    }


    public List<com.sodol.ucai.session.Session> sessions() { return sessions; }

    public ProjectStore sessionStore() {
        return createProjectStore(loadedSettings == null ? getDatabaseSettings() : loadedSettings);
    }

    public CodexStore codexStore() {
        return new CodexStore(createProjectStore(loadedSettings == null ? getDatabaseSettings() : loadedSettings));
    }

    public void newSession(final UUID projectId) {
        ensureLoaded(new Runnable() {
            @Override public void run() {
                if (projectId == null) { chooseSessionProject(); return; }
                Project project = catalog.projects.get(projectId);
                if (project == null) return;
                if (catalog.isArchived(projectId)) { showError(new IllegalStateException("Restore the project first.")); return; }
                if (newSessionDialog != null && !newSessionDialog.isDisposed()) {
                    newSessionDialog.getShell().forceActive();
                    return;
                }
                final ProjectCatalog defaults = catalog;
                String directory = project.primaryDirectory == null ? "" : project.primaryDirectory;
                newSessionDialog = new SessionSettingsDialog(app.getShell(), "New Session — " + project.name,
                        null, directory, new java.util.EnumMap<>(Map.of(AgentType.CODEX, CodexConfig.from(defaults, projectId),
                                AgentType.CODEX_TERMINAL, com.sodol.ucai.codex_terminal.CodexTerminalConfig.from(defaults, projectId),
                                AgentType.CLAUDE, ClaudeConfig.from(defaults, projectId),
                                AgentType.ANTHROPIC, com.sodol.ucai.anthropic.AnthropicConfig.from(defaults, projectId),
                                AgentType.QWEN, com.sodol.ucai.qwen.QwenConfig.from(defaults, projectId))), defaults.promptBodies(projectId, PromptType.SYSTEM), true,
                        new SessionSettingsDialog.SaveAction() {
                            @Override public void save(final SessionSettingsDialog dialog) {
                                try {
                                    final SessionConfig config = dialog.readConfig();
                                    final AgentType type = dialog.agentType();
                                    final String name = dialog.name();
                                    final String cwd = dialog.directory();
                                    final UUID[] created = new UUID[1];
                                    execute("Creating session", false, new DatabaseWork() {
                                        @Override public void run(ProjectStore store) throws Exception {
                                            created[0] = type.create(store, defaults, projectId, name, cwd, config);
                                        }
                                    }, new Runnable() {
                                        @Override public void run() {
                                            dialog.saved();
                                            openSession(created[0]);
                                        }
                                    });
                                } catch (Exception error) { dialog.failed(error.getMessage()); }
                            }
                        });
                // No agent exists yet, so the picker shows the last catalogue read from each agent,
                // and Refresh starts the selected agent just long enough to list its models.
                final SessionSettingsDialog dialog = newSessionDialog;
                newSessionDialog.useModelCatalogue(new SessionSettingsDialog.CatalogueSource() {
                    @Override public java.util.List<com.sodol.ucai.session.AgentModels.Choice> catalogue(AgentType agent) {
                        return modelCatalogue(agent);
                    }
                }, new SessionSettingsDialog.ModelSource() {
                    @Override public void models(AgentType agent,
                                                 Consumer<java.util.List<com.sodol.ucai.session.AgentModels.Choice>> done,
                                                 Consumer<String> failed) {
                        readModelList(dialog, agent, done, failed);
                    }
                });
                newSessionDialog.open();
            }
        });
    }

    /**
     * Refresh in the New Session dialog. The dialog's unsaved settings for this agent decide its home,
     * base URL and native options; its working directory is used when it exists. The agent runs on
     * its own thread, since a CLI agent can take most of a minute to start.
     */
    private void readModelList(SessionSettingsDialog dialog, final AgentType agent,
                               final Consumer<java.util.List<com.sodol.ucai.session.AgentModels.Choice>> done,
                               final Consumer<String> failed) {
        final SessionConfig config;
        try { config = dialog.readConfig(); }
        catch (Exception error) { failed.accept(error.getMessage()); return; }
        Path typed = null;
        try { if (!dialog.directory().isEmpty()) typed = Path.of(dialog.directory()); }
        catch (java.nio.file.InvalidPathException error) { log.debug("Model list: ignoring working directory {}", dialog.directory()); }
        final Path directory = typed != null && java.nio.file.Files.isDirectory(typed) ? typed : null;
        final com.sodol.ucai.session.AgentHomes homes = agentHomes;
        final com.sodol.ucai.qwen.QwenSettings qwen = qwenSettings();
        final com.sodol.ucai.anthropic.AnthropicSettings anthropic = anthropicSettings();
        final Display display = app.getDisplay();
        Thread reader = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final com.fasterxml.jackson.databind.JsonNode response =
                            com.sodol.ucai.session.ModelListing.read(agent, config, directory, homes, qwen, anthropic);
                    if (stopped || display.isDisposed()) return;
                    display.asyncExec(new Runnable() {
                        @Override public void run() {
                            if (stopped) return;
                            saveModelCatalogue(agent, response);
                            done.accept(com.sodol.ucai.session.AgentModels.parse(agent, response));
                        }
                    });
                } catch (final Exception error) {
                    log.warn("Could not read the {} model list", agent.label, error);
                    if (stopped || display.isDisposed()) return;
                    display.asyncExec(new Runnable() {
                        @Override public void run() {
                            if (!stopped) failed.accept(error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
                        }
                    });
                }
            }
        }, "ucai-model-list");
        reader.setDaemon(true);
        reader.start();
    }

    public void importCodexSession(final UUID projectId) {
        if (projectId == null) return;
        ensureLoaded(new Runnable() {
            @Override public void run() {
                if (importDialog != null && !importDialog.isDisposed()) {
                    importDialog.getShell().forceActive();
                    return;
                }
                Project project = catalog.projects.get(projectId);
                if (project == null) return;
                if (catalog.isArchived(projectId)) { showError(new IllegalStateException("Restore the project first.")); return; }
                final ProjectCatalog defaults = catalog;
                final CodexConfig config = CodexConfig.from(defaults, projectId);
                final Path cwd = app.getWorkingDirectory();
                CodexImports imports = new CodexImports(createProjectStore(loadedSettings), cwd, null, agentHomes);
                importDialog = new CodexImportDialog(app.getShell(), app, catalog.displayPath(projectId), imports,
                        new CodexImportDialog.SaveAction() {
                            @Override public void save(final CodexImportDialog dialog) {
                                UUID existing = dialog.existingSession();
                                if (existing != null) {
                                    dialog.getShell().dispose();
                                    openSession(existing);
                                    return;
                                }
                                final String nativeId = dialog.threadId();
                                final String name = dialog.name();
                                final String directory = dialog.directory();
                                final UUID[] imported = new UUID[1];
                                execute("Importing Codex session", false, new DatabaseWork() {
                                    @Override public void run(ProjectStore store) throws Exception {
                                        imported[0] = new CodexImports(store, cwd, null, agentHomes).importThread(
                                                defaults, projectId, nativeId, name, directory, config).sessionId();
                                    }
                                }, new Runnable() {
                                    @Override public void run() {
                                        dialog.getShell().dispose();
                                        projectsFrame.select(imported[0]);
                                        openSession(imported[0]);
                                    }
                                });
                            }
                        });
                importDialog.open();
            }
        });
    }

    private void chooseSessionProject() {
        final List<Project> choices = new ArrayList<>();
        for (Project project : catalog.projects.values()) if (!catalog.isArchived(project.id)) choices.add(project);
        if (choices.isEmpty()) { createProject(null); return; }
        final Shell dialog = new Shell(app.getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
        dialog.setText("New Session");
        dialog.setLayout(new GridLayout(2, false));
        new Label(dialog, SWT.NONE).setText("Project:");
        final Combo project = new Combo(dialog, SWT.DROP_DOWN | SWT.READ_ONLY);
        for (Project choice : choices) project.add(catalog.displayPath(choice.id));
        project.select(0);
        project.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        Button next = new Button(dialog, SWT.PUSH);
        next.setText("Next");
        next.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) {
                UUID id = choices.get(project.getSelectionIndex()).id;
                dialog.dispose();
                newSession(id);
            }
        });
        Button cancel = new Button(dialog, SWT.PUSH);
        cancel.setText("Cancel");
        cancel.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { dialog.dispose(); }
        });
        dialog.setDefaultButton(next);
        dialog.pack();
        dialog.open();
    }

    public void openSession(UUID id) {
        if (id == null) return;
        SessionChatFrame existing = sessionFrames.get(id);
        if (existing != null && !existing.isDisposed()) { app.activate(existing); return; }
        try { app.route(createSessionFrame(id, null), PanelName.CENTER_RIGHT); }
        catch (RuntimeException error) {
            log.error("Could not create session frame {}", id, error);
            showError(error);
        }
    }

    private SessionChatFrame createSessionFrame(UUID id, ObjectNode suffix) {
        SessionChatFrame frame = new SessionChatFrame(this, id);
        try {
            if (suffix != null) frame.loadPersistenceSuffix(suffix);
            sessionFrames.put(id, frame);
            frame.createContent();
            return frame;
        } catch (RuntimeException error) {
            sessionFrames.remove(id);
            frames.remove(frame);
            app.removeFrame(frame);
            frame.dispose();
            throw error;
        }
    }

    @Override public ContentFrame getOrCreateFrame(String frameClassName, ObjectNode suffix) {
        if (!SessionChatFrame.class.getName().equals(frameClassName)) return super.getOrCreateFrame(frameClassName, suffix);
        if (suffix == null) return null;
        final UUID id;
        try { id = UUID.fromString(suffix.path("sessionId").asText()); }
        catch (IllegalArgumentException error) {
            log.warn("Ignoring an invalid saved session frame identity.", error);
            return null;
        }
        SessionChatFrame existing = sessionFrames.get(id);
        if (existing != null && !existing.isDisposed()) return existing;
        try { return createSessionFrame(id, suffix); }
        catch (RuntimeException error) {
            log.error("Could not restore session frame {}", id, error);
            return null;
        }
    }

    @Override public void onFrameClosed(ContentFrame frame) {
        frames.remove(frame);
        if (frame instanceof SessionChatFrame chat) sessionFrames.remove(chat.id());
    }

    /** The session and every branch below it, from the loaded list, parents first. */
    private List<com.sodol.ucai.session.Session> subtree(com.sodol.ucai.session.Session root) {
        List<com.sodol.ucai.session.Session> result = new ArrayList<>();
        result.add(root);
        for (int i = 0; i < result.size(); i++) {
            for (com.sodol.ucai.session.Session session : sessions) {
                if (result.get(i).id().equals(session.parentId())) result.add(session);
            }
        }
        return result;
    }

    /** Archiving a session archives its branches, so every tab in the subtree must be closed. */
    public void archiveSession(final com.sodol.ucai.session.Session session) {
        if (busy) return;
        for (com.sodol.ucai.session.Session member : subtree(session)) {
            if (sessionFrames.containsKey(member.id())) {
                showError(new IllegalStateException(member.id().equals(session.id())
                        ? "Close the session tab before archiving or restoring it."
                        : "Close the tab of branch " + member.label() + " before archiving or restoring this session."));
                return;
            }
        }
        execute("Updating session", false, new DatabaseWork() {
            @Override public void run(ProjectStore store) throws Exception {
                new SessionStore(store.database(), store.schema()).archive(session.id(), session.revision(), !session.effectiveArchived());
            }
        }, null);
    }

    /** Deletes the session and its branches; their open tabs close first. */
    public void deleteSession(final com.sodol.ucai.session.Session session) {
        if (busy) return;
        final List<com.sodol.ucai.session.Session> tree = subtree(session);
        String branches = tree.size() == 1 ? "" : tree.size() == 2 ? " and its branch" : " and its " + (tree.size() - 1) + " branches";
        if (confirm("Delete Session", "Permanently delete session '" + session.label() + "'" + branches
                + " from UCAI, including the saved conversation and draft?\n\n"
                + "Open chats will close. Native Codex/Claude history and project files will stay on disk.\n"
                + "Qwen and Claude API sessions have no native history; their conversation exists only in UCAI.",
                SWT.YES | SWT.NO) != SWT.YES) return;
        List<SessionChatFrame> open = new ArrayList<>();
        for (com.sodol.ucai.session.Session member : tree) {
            SessionChatFrame frame = sessionFrames.get(member.id());
            if (frame != null && !frame.isDisposed()) open.add(frame);
        }
        closeFrames(open, new Runnable() {
            @Override public void run() {
                execute("Deleting session", false, new DatabaseWork() {
                    @Override public void run(ProjectStore store) throws Exception {
                        new SessionStore(store.database(), store.schema()).delete(session.id(), session.revision());
                    }
                }, new Runnable() {
                    @Override public void run() { projectsFrame.select(session.projectId()); }
                });
            }
        });
    }

    /** Closes the frames one after another, saving each; then runs only if all of them closed. */
    private void closeFrames(final List<SessionChatFrame> open, final Runnable then) {
        if (open.isEmpty()) { then.run(); return; }
        setBusy(true);
        try {
            open.get(0).closeAfterSaving(new java.util.function.Consumer<Boolean>() {
                @Override public void accept(Boolean closed) {
                    setBusy(false);
                    if (closed) closeFrames(open.subList(1, open.size()), then);
                }
            });
        } catch (RuntimeException error) {
            setBusy(false);
            showError(error);
        }
    }

    /**
     * Branches a Claude API or Qwen session into a new session under it. beforeTurn is the
     * submission to branch before, whose text becomes the branch's draft; null copies the whole
     * conversation. The new session opens when done.
     */
    public void branchSession(final com.sodol.ucai.session.Session session, final String beforeTurn) {
        if (busy) return;
        if (!AgentType.of(session).isApi()) {
            showError(new IllegalArgumentException("Only Claude API and Qwen sessions can be branched."));
            return;
        }
        if (catalog.isArchived(session.projectId())) {
            showError(new IllegalStateException("Restore the project before branching its sessions."));
            return;
        }
        String note = (beforeTurn == null
                ? "The branch gets a copy of the whole conversation."
                : "The branch gets the conversation before this message; the message goes into its input to edit and send.")
                + "\nIt shares this session's working directory: files changed later are not branched.";
        nameDialog("Branch Session", session.name() + " (branch)", "Branch", note, new java.util.function.BiConsumer<String, Shell>() {
            @Override public void accept(final String value, final Shell dialog) {
                final UUID[] created = new UUID[1];
                execute("Branching session", false, new DatabaseWork() {
                    @Override public void run(ProjectStore store) throws Exception {
                        created[0] = new SessionStore(store.database(), store.schema()).branch(session.id(), value, beforeTurn);
                    }
                }, new Runnable() {
                    @Override public void run() {
                        dialog.dispose();
                        projectsFrame.select(created[0]);
                        openSession(created[0]);
                    }
                });
            }
        });
    }

    public void renameSession(final com.sodol.ucai.session.Session session) {
        if (busy) return;
        nameDialog("Rename Session", session.name(), "Save", null, new java.util.function.BiConsumer<String, Shell>() {
            @Override public void accept(final String value, Shell dialog) {
                execute("Renaming session", false, new DatabaseWork() {
                    @Override public void run(ProjectStore store) throws Exception {
                        new SessionStore(store.database(), store.schema()).rename(session.id(), session.revision(), value);
                    }
                }, dialog::dispose);
            }
        });
    }

    /** A one-field name dialog with an optional note; save gets the name and closes the dialog itself on success. */
    private void nameDialog(String title, String initial, String saveText, String note,
                            final java.util.function.BiConsumer<String, Shell> save) {
        final Shell dialog = new Shell(app.getShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
        dialog.setText(title);
        dialog.setLayout(new GridLayout(2, false));
        if (note != null) {
            Label label = new Label(dialog, SWT.WRAP);
            label.setText(note);
            GridData noteData = new GridData(SWT.FILL, SWT.CENTER, true, false);
            noteData.horizontalSpan = 2;
            noteData.widthHint = 400;
            label.setLayoutData(noteData);
        }
        final Text name = new Text(dialog, SWT.BORDER | SWT.SINGLE);
        name.setText(initial);
        GridData data = new GridData(SWT.FILL, SWT.CENTER, true, false);
        data.horizontalSpan = 2;
        data.widthHint = 400;
        name.setLayoutData(data);
        Button ok = new Button(dialog, SWT.PUSH);
        ok.setText(saveText);
        ok.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) {
                if (!busy) save.accept(name.getText(), dialog);
            }
        });
        Button cancel = new Button(dialog, SWT.PUSH);
        cancel.setText("Cancel");
        cancel.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { if (!busy) dialog.dispose(); }
        });
        dialog.addListener(SWT.Close, new Listener() {
            @Override public void handleEvent(Event event) { event.doit = !busy; }
        });
        dialog.setDefaultButton(ok);
        dialog.pack();
        dialog.open();
        name.selectAll();
        name.setFocus();
    }

    private interface DatabaseWork {
        void run(ProjectStore store) throws Exception;
    }
}
