package com.sodol.ucai.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.project.ProjectStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Shared UI/HTTP import operations. All methods perform blocking native/database I/O. */
public final class CodexImports {
    private final CodexStore store;
    private final Path directory;
    private final List<String> commandOverride;
    private final com.sodol.ucai.session.AgentHomes homes;

    public CodexImports(ProjectStore projects, Path directory) { this(projects, directory, null); }

    public CodexImports(ProjectStore projects, Path directory, List<String> commandOverride) {
        this(projects, directory, commandOverride, new com.sodol.ucai.session.AgentHomes());
    }

    public CodexImports(ProjectStore projects, Path directory, List<String> commandOverride,
                        com.sodol.ucai.session.AgentHomes homes) {
        this.homes = homes;
        store = new CodexStore(projects);
        this.directory = directory;
        this.commandOverride = commandOverride == null ? null : List.copyOf(commandOverride);
    }

    public ObjectNode list(String cursor, int limit, String search, boolean archived, boolean includeSubagents) throws Exception {
        ObjectNode page;
        try (CodexHistory history = new CodexHistory(directory, commandOverride, homes.environment(com.sodol.ucai.session.AgentType.CODEX, null))) {
            page = history.list(cursor, limit, search, archived, includeSubagents);
        }
        List<String> ids = new ArrayList<>();
        for (JsonNode thread : page.path("data")) ids.add(thread.path("id").asText());
        Map<String, CodexStore.NativeSession> existing = store.nativeSessions(ids);
        for (JsonNode thread : page.path("data")) {
            CodexStore.NativeSession session = existing.get(thread.path("id").asText());
            if (session != null && thread instanceof ObjectNode entry) {
                entry.putObject("ucai").put("sessionId", session.sessionId().toString())
                        .put("projectId", session.projectId().toString());
            }
        }
        return page;
    }

    /** Read-only preview: no UCAI writes, input ownership, native resume or agent turn. */
    public ObjectNode read(String threadId) throws Exception {
        CodexHistory.validateId(threadId);
        try (CodexHistory history = new CodexHistory(directory, commandOverride, homes.environment(com.sodol.ucai.session.AgentType.CODEX, null))) { return history.read(threadId); }
    }

    public CodexStore.Imported importThread(ProjectCatalog defaults, UUID projectId, String threadId,
                                            String name, String cwd, CodexConfig config) throws Exception {
        CodexHistory.validateId(threadId);
        if (!defaults.projects.containsKey(projectId)) throw new IllegalArgumentException("Project does not exist.");
        config.validate();
        // Retry remains safe even if the native history was moved or removed after the successful import.
        CodexStore.NativeSession existing = store.nativeSession(threadId);
        if (existing != null) return CodexStore.alreadyImported(existing, projectId);
        if (defaults.isArchived(projectId)) throw new IllegalArgumentException("Restore the project before importing a session.");
        // Pin the profile used for the preview, so later application-home changes cannot redirect resume.
        CodexConfig imported = new com.fasterxml.jackson.databind.ObjectMapper().convertValue(config, CodexConfig.class);
        imported.agentHome = homes.effective(com.sodol.ucai.session.AgentType.CODEX, null).toString();
        return store.importThread(defaults, projectId, name, cwd, imported, read(threadId));
    }
}
