package com.sodol.ucai.project;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.ucai.db.UcaiDatabase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** PostgreSQL persistence for project management, isolated from earlier UCAI tables. */
public final class ProjectStore {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final String SCHEMA = "ucai_project_management";
    private final UcaiDatabase database;
    private final String schema;

    public ProjectStore(UcaiDatabase database) {
        this(database, SCHEMA);
    }

    /** Alternate schema is used by the isolated integration checks. */
    public ProjectStore(UcaiDatabase database, String schema) {
        if (!schema.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Invalid schema name.");
        this.database = database;
        this.schema = schema;
    }

    public UcaiDatabase database() { return database; }
    public String schema() { return schema; }

    public void initialize() throws Exception {
        try (Connection connection = database.openConnection()) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(20);
                statement.execute("SET LOCAL lock_timeout = '5s'");
                statement.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
                statement.execute("""
                        CREATE TABLE IF NOT EXISTS %s.prompt_library (
                            singleton integer PRIMARY KEY CHECK (singleton = 1),
                            schema_version integer NOT NULL,
                            revision bigint NOT NULL,
                            prompts jsonb NOT NULL CHECK (jsonb_typeof(prompts) = 'object'),
                            initial_prompts jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(initial_prompts) = 'object')
                        )
                        """.formatted(schema));
                statement.execute("ALTER TABLE " + schema + ".prompt_library ADD COLUMN IF NOT EXISTS "
                        + "initial_prompts jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(initial_prompts) = 'object')");
                statement.execute("INSERT INTO " + schema
                        + ".prompt_library (singleton, schema_version, revision, prompts, initial_prompts)"
                        + " VALUES (1, 2, 1, '{}'::jsonb, '{}'::jsonb) ON CONFLICT DO NOTHING");
                boolean migrateSources = statement.executeUpdate("UPDATE " + schema
                        + ".prompt_library SET schema_version = 2, revision = revision + 1"
                        + " WHERE singleton = 1 AND schema_version = 1") != 0;
                statement.execute("""
                        CREATE TABLE IF NOT EXISTS %s.project (
                            id uuid PRIMARY KEY,
                            parent_id uuid REFERENCES %s.project(id) ON DELETE RESTRICT,
                            name text NOT NULL CHECK (length(btrim(name)) > 0),
                            description text NOT NULL,
                            primary_directory text,
                            archived boolean NOT NULL DEFAULT false,
                            next_session_number integer NOT NULL DEFAULT 1 CHECK (next_session_number > 0),
                            defaults jsonb NOT NULL CHECK (jsonb_typeof(defaults) = 'object'),
                            revision bigint NOT NULL,
                            updated_at timestamptz NOT NULL DEFAULT now(),
                            CHECK (parent_id IS NULL OR parent_id <> id)
                        )
                        """.formatted(schema, schema));
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS project_root_name ON " + schema
                        + ".project (lower(name)) WHERE parent_id IS NULL");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS project_child_name ON " + schema
                        + ".project (parent_id, lower(name)) WHERE parent_id IS NOT NULL");
                com.sodol.ucai.session.SessionStore.initialize(connection, schema);
                com.sodol.ucai.codex.CodexStore.initialize(connection, schema);
                com.sodol.ucai.codex_terminal.CodexTerminalStore.initialize(connection, schema);
                com.sodol.ucai.claude.ClaudeStore.initialize(connection, schema);
                com.sodol.ucai.anthropic.AnthropicStore.initialize(connection, schema);
                com.sodol.ucai.qwen.QwenStore.initialize(connection, schema);
                if (migrateSources) migratePromptSources(connection);
                else read(connection);
                connection.commit();
                log.debug("Project-management schema is ready.");
            } catch (Exception error) {
                connection.rollback();
                throw error;
            }
        }
    }

    public ProjectCatalog load() throws Exception {
        try (Connection connection = database.openConnection()) {
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            try {
                ProjectCatalog catalog = read(connection);
                catalog.validate();
                connection.commit();
                return catalog;
            } catch (Exception error) {
                connection.rollback();
                throw error;
            }
        }
    }

    public void save(Project draft, Map<String, String> initialPromptRenames) throws Exception {
        save(draft, Map.of(), initialPromptRenames, java.util.Set.of());
    }

    /** Editors resolve their own selections; partial API edits can request repair of omitted selections. */
    public void save(Project draft, Map<String, String> systemRenames, Map<String, String> initialRenames,
                     java.util.Set<PromptType> adjustOwnSelections) throws Exception {
        Project saved = draft.copy();
        saved.normalize();
        try (Connection connection = database.openConnection()) {
            connection.setAutoCommit(false);
            try {
                lock(connection);
                ProjectCatalog before = read(connection);
                checkRevision(before.projects.get(saved.id), saved.revision);
                try (PreparedStatement statement = connection.prepareStatement("SELECT max(number) FROM " + schema
                        + ".session WHERE project_id = ?")) {
                    statement.setQueryTimeout(15);
                    statement.setObject(1, saved.id);
                    try (ResultSet result = statement.executeQuery()) {
                        result.next();
                        if (saved.nextSessionNumber <= result.getInt(1))
                            throw new IllegalArgumentException("Next session number must exceed the project's existing session numbers.");
                    }
                }
                Map<UUID, Project> updated = new LinkedHashMap<>(before.projects);
                updated.put(saved.id, saved);
                ProjectCatalog after = new ProjectCatalog(updated, before.systemPrompts, before.initialPrompts, before.promptRevision);
                // Validate the proposed ancestry before traversing descendants.
                after.lineage(saved.id);
                for (PromptType type : PromptType.values()) {
                    String selected = type.selection(saved.defaults);
                    if (selected != null && !selected.isEmpty() && type.source(saved.defaults) == null) {
                        ProjectCatalog.Prompt resolved = after.resolvePrompt(saved.id, type, selected, null);
                        if (resolved != null) type.select(saved.defaults, selected, resolved.source());
                    }
                }
                Map<UUID, Project> changed = new LinkedHashMap<>();
                changed.put(saved.id, saved);

                for (PromptType type : PromptType.values()) {
                    Map<String, String> library = type.library(saved.defaults);
                    if (library == null) library = Map.of();
                    Map<String, String> renames = type == PromptType.SYSTEM ? systemRenames : initialRenames;
                    for (Project project : before.projects.values()) {
                        if (project.id.equals(saved.id) && !adjustOwnSelections.contains(type)) continue;
                        String selected = type.selection(project.defaults);
                        if (selected == null || selected.isEmpty()) continue;
                        ProjectCatalog.Prompt original = before.resolvePrompt(project.id, type, selected, type.source(project.defaults));
                        if (original == null || !original.source().equals(saved.id.toString())) continue;
                        String next = ProjectCatalog.renamed(selected, renames);
                        if (!library.containsKey(next)) next = "";
                        if (selected.equals(next)) continue;
                        Project corrected = changed.containsKey(project.id) ? changed.get(project.id) : project.copy();
                        type.select(corrected.defaults, next, next.isEmpty() ? null : saved.id.toString());
                        changed.put(corrected.id, corrected);
                    }
                }
                updated.putAll(changed);
                after = new ProjectCatalog(updated, before.systemPrompts, before.initialPrompts, before.promptRevision);
                after.validate();
                for (Project project : changed.values()) write(connection, project);
                connection.commit();
                log.debug("Saved project {} and {} affected default references.", saved.id, changed.size() - 1);
            } catch (Exception error) {
                connection.rollback();
                throw error;
            }
        }
    }

    public void archive(UUID id, long revision, boolean archived) throws Exception {
        try (Connection connection = database.openConnection()) {
            connection.setAutoCommit(false);
            try {
                lock(connection);
                ProjectCatalog catalog = read(connection);
                Project current = catalog.projects.get(id);
                checkRevision(current, revision);
                if (current == null) throw new IllegalArgumentException("Project no longer exists.");
                if (!archived && current.parentId != null && catalog.isArchived(current.parentId)) {
                    throw new IllegalArgumentException("Restore the archived parent first.");
                }
                Project changed = current.copy();
                changed.archived = archived;
                write(connection, changed);
                connection.commit();
                log.debug("Project {} archived={}.", id, archived);
            } catch (Exception error) {
                connection.rollback();
                throw error;
            }
        }
    }

    public void delete(UUID id, long revision) throws Exception {
        try (Connection connection = database.openConnection()) {
            connection.setAutoCommit(false);
            try {
                lock(connection);
                ProjectCatalog catalog = read(connection);
                checkRevision(catalog.projects.get(id), revision);
                for (Project project : catalog.projects.values()) {
                    if (id.equals(project.parentId)) {
                        throw new IllegalArgumentException("Move or delete this project's subprojects first.");
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT 1 FROM " + schema + ".session WHERE project_id = ? LIMIT 1")) {
                    statement.setObject(1, id);
                    try (ResultSet result = statement.executeQuery()) {
                        if (result.next()) throw new IllegalArgumentException("This project has sessions. Delete its sessions first, or archive the project to retain their history.");
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM " + schema + ".project WHERE id = ? AND revision = ?")) {
                    statement.setObject(1, id);
                    statement.setLong(2, revision);
                    if (statement.executeUpdate() != 1) throw new IllegalStateException("Project changed. Refresh and try again.");
                }
                connection.commit();
                log.debug("Deleted project metadata {}.", id);
            } catch (Exception error) {
                connection.rollback();
                throw error;
            }
        }
    }

    public void saveSystemPrompts(Map<String, String> prompts, Map<String, String> renames,
                                  long expectedRevision) throws Exception {
        savePromptLibraries(prompts, renames, null, Map.of(), expectedRevision);
    }

    public void saveInitialPrompts(Map<String, String> prompts, Map<String, String> renames,
                                   long expectedRevision) throws Exception {
        savePromptLibraries(null, Map.of(), prompts, renames, expectedRevision);
    }

    /** Both global libraries and every affected project reference commit together. null leaves a library unchanged. */
    public void savePromptLibraries(Map<String, String> systems, Map<String, String> systemRenames,
                                    Map<String, String> initials, Map<String, String> initialRenames,
                                    long expectedRevision) throws Exception {
        for (Map<String, String> library : java.util.Arrays.asList(systems, initials)) {
            if (library == null) continue;
            for (Map.Entry<String, String> entry : library.entrySet()) {
                if (entry.getKey() == null || entry.getKey().isBlank()
                        || entry.getValue() == null || entry.getValue().isBlank())
                    throw new IllegalArgumentException("Prompts need a name and body.");
            }
        }
        try (Connection connection = database.openConnection()) {
            connection.setAutoCommit(false);
            try {
                lock(connection);
                ProjectCatalog before = read(connection);
                if (before.promptRevision != expectedRevision)
                    throw new IllegalStateException("Global prompt libraries changed in another window. Refresh before editing.");
                Map<String, String> savedSystems = systems == null ? before.systemPrompts : systems;
                Map<String, String> savedInitials = initials == null ? before.initialPrompts : initials;
                Map<UUID, Project> updated = new LinkedHashMap<>(before.projects);
                Map<UUID, Project> changed = new LinkedHashMap<>();
                for (PromptType type : PromptType.values()) {
                    if (type == PromptType.SYSTEM ? systems == null : initials == null) continue;
                    Map<String, String> library = type == PromptType.SYSTEM ? savedSystems : savedInitials;
                    Map<String, String> renames = type == PromptType.SYSTEM ? systemRenames : initialRenames;
                    for (Project project : before.projects.values()) {
                        String selected = type.selection(project.defaults);
                        if (selected == null || selected.isEmpty()) continue;
                        ProjectCatalog.Prompt original = before.resolvePrompt(project.id, type, selected, type.source(project.defaults));
                        if (original == null || !original.source().equals("global")) continue;
                        String next = ProjectCatalog.renamed(selected, renames);
                        if (!library.containsKey(next)) next = "";
                        if (!next.equals(selected)) {
                            Project corrected = changed.containsKey(project.id) ? changed.get(project.id) : project.copy();
                            type.select(corrected.defaults, next, next.isEmpty() ? null : "global");
                            changed.put(corrected.id, corrected);
                        }
                    }
                }
                updated.putAll(changed);
                new ProjectCatalog(updated, savedSystems, savedInitials, before.promptRevision).validate();
                for (Project project : changed.values()) write(connection, project);
                try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE " + schema + ".prompt_library SET prompts = ?::jsonb, initial_prompts = ?::jsonb,"
                                + " revision = revision + 1 WHERE singleton = 1")) {
                    statement.setQueryTimeout(15);
                    statement.setString(1, JSON.writeValueAsString(savedSystems));
                    statement.setString(2, JSON.writeValueAsString(savedInitials));
                    statement.executeUpdate();
                }
                connection.commit();
                log.debug("Saved global prompt libraries ({} system, {} initial).", savedSystems.size(), savedInitials.size());
            } catch (Exception error) {
                connection.rollback();
                throw error;
            }
        }
    }

    /** Pin existing name-only selections before the additive libraries become editable. */
    private void migratePromptSources(Connection connection) throws Exception {
        ProjectCatalog before = read(connection);
        Map<UUID, Project> updated = new LinkedHashMap<>(before.projects);
        for (Project project : before.projects.values()) {
            Project changed = project.copy();
            boolean needsSave = false;
            ProjectDefaults effective = before.effective(project.id);
            for (PromptType type : PromptType.values()) {
                String selected = type.selection(effective);
                ProjectCatalog.Prompt resolved = before.resolvePrompt(project.id, type, selected, type.source(effective));
                if (resolved == null) continue;
                if (type.selection(project.defaults) != null && type.source(project.defaults) == null) {
                    type.select(changed.defaults, selected, resolved.source());
                    needsSave = true;
                } else if (type.selection(project.defaults) == null && project.parentId != null) {
                    ProjectDefaults parent = before.effective(project.parentId);
                    ProjectCatalog.Prompt inherited = before.resolvePrompt(project.parentId, type,
                            type.selection(parent), type.source(parent));
                    if (inherited != null && !inherited.source().equals(resolved.source())) {
                        // A legacy child library could change the body of an inherited name.
                        type.select(changed.defaults, selected, resolved.source());
                        needsSave = true;
                    }
                }
            }
            if (needsSave) {
                write(connection, changed);
                updated.put(changed.id, changed);
            }
        }
        new ProjectCatalog(updated, before.systemPrompts, before.initialPrompts, before.promptRevision).validate();
    }

    private void checkRevision(Project current, long expected) {
        if ((current == null && expected != 0) || (current != null && current.revision != expected)) {
            throw new IllegalStateException("This project changed in another window. Refresh before saving.");
        }
    }

    private void lock(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(10);
            statement.execute("SET LOCAL lock_timeout = '5s'");
            statement.execute("LOCK TABLE " + schema + ".project, " + schema
                    + ".prompt_library IN SHARE ROW EXCLUSIVE MODE");
        }
    }

    /** Read using a caller-owned transaction, including during atomic session creation. */
    public ProjectCatalog read(Connection connection) throws Exception {
        Map<String, String> prompts;
        Map<String, String> initialPrompts;
        long promptRevision;
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(15);
            try (ResultSet result = statement.executeQuery(
                    "SELECT schema_version, revision, prompts::text, initial_prompts::text FROM " + schema + ".prompt_library WHERE singleton = 1")) {
                if (!result.next() || result.getInt(1) != 2) {
                    throw new IllegalStateException("Unsupported project-management schema version.");
                }
                promptRevision = result.getLong(2);
                prompts = JSON.readValue(result.getString(3), new TypeReference<LinkedHashMap<String, String>>() {});
                initialPrompts = JSON.readValue(result.getString(4), new TypeReference<LinkedHashMap<String, String>>() {});
            }
        }
        Map<UUID, Project> projects = new LinkedHashMap<>();
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(15);
            try (ResultSet result = statement.executeQuery("SELECT * FROM " + schema + ".project ORDER BY lower(name), id")) {
                while (result.next()) {
                    Project project = new Project();
                    project.id = result.getObject("id", UUID.class);
                    project.parentId = result.getObject("parent_id", UUID.class);
                    project.name = result.getString("name");
                    project.description = result.getString("description");
                    project.primaryDirectory = result.getString("primary_directory");
                    project.archived = result.getBoolean("archived");
                    project.nextSessionNumber = result.getInt("next_session_number");
                    project.defaults = JSON.readValue(result.getString("defaults"), ProjectDefaults.class);
                    project.revision = result.getLong("revision");
                    projects.put(project.id, project);
                }
            }
        }
        return new ProjectCatalog(projects, prompts, initialPrompts, promptRevision);
    }

    private void write(Connection connection, Project project) throws Exception {
        String sql = """
                INSERT INTO %s.project
                    (id, parent_id, name, description, primary_directory, archived,
                     next_session_number, defaults, revision)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                ON CONFLICT (id) DO UPDATE SET
                    parent_id = excluded.parent_id, name = excluded.name,
                    description = excluded.description, primary_directory = excluded.primary_directory,
                    archived = excluded.archived, next_session_number = excluded.next_session_number,
                    defaults = excluded.defaults, revision = excluded.revision, updated_at = now()
                """.formatted(schema);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(15);
            statement.setObject(1, project.id);
            statement.setObject(2, project.parentId);
            statement.setString(3, project.name);
            statement.setString(4, project.description);
            statement.setString(5, project.primaryDirectory);
            statement.setBoolean(6, project.archived);
            statement.setInt(7, project.nextSessionNumber);
            statement.setString(8, JSON.writeValueAsString(project.defaults));
            statement.setLong(9, project.revision + 1);
            statement.executeUpdate();
        }
    }
}
