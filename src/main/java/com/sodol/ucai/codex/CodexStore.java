package com.sodol.ucai.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.db.UcaiDatabase;
import com.sodol.ucai.project.Project;
import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.project.ProjectStore;
import com.sodol.ucai.session.Session;
import com.sodol.ucai.session.SessionStore;
import com.sodol.ucai.session.SessionData;
import com.sodol.ucai.session.SessionDirectory;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Durable Codex configuration, native identity, drafts and the original ordered event stream. */
public final class CodexStore {
    public static final String AI = "openai";
    public static final String AGENT = "codex-app-server";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ProjectStore projects;
    private final UcaiDatabase database;
    private final String schema;

    public record Data(Session session, CodexConfig config, String threadId, String nativeSessionId,
                       JsonNode draft, JsonNode threadSnapshot, long revision) implements SessionData {
        @Override public String nativeId() { return threadId; }
        @Override public Data withSession(Session value) {
            return new Data(value, config, threadId, nativeSessionId, draft, threadSnapshot, revision);
        }
    }
    public record Event(long sequence, Instant time, String direction, JsonNode payload) { }
    public record Write(String direction, JsonNode payload) { }
    public record Imported(UUID sessionId, boolean imported) { }
    public record NativeSession(UUID sessionId, UUID projectId) { }

    public CodexStore(ProjectStore projects) {
        this.projects = projects;
        database = projects.database();
        schema = projects.schema();
    }

    public SessionStore sessions() { return new SessionStore(database, schema); }

    public static void initialize(Connection connection, String schema) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(20);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s.codex_session (
                        session_id uuid PRIMARY KEY REFERENCES %s.session(id) ON DELETE RESTRICT,
                        schema_version integer NOT NULL DEFAULT 1 CHECK (schema_version = 1),
                        config jsonb NOT NULL CHECK (jsonb_typeof(config) = 'object'),
                        thread_id text, native_session_id text,
                        thread_snapshot jsonb,
                        draft jsonb NOT NULL DEFAULT '{"text":"","files":[]}'::jsonb,
                        next_event_number bigint NOT NULL DEFAULT 1,
                        revision bigint NOT NULL DEFAULT 1
                    )
                    """.formatted(schema, schema));
            statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS codex_session_native_thread ON "
                    + schema + ".codex_session (thread_id) WHERE thread_id IS NOT NULL");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s.codex_event (
                        session_id uuid NOT NULL REFERENCES %s.codex_session(session_id) ON DELETE RESTRICT,
                        sequence bigint NOT NULL,
                        created_at timestamptz NOT NULL DEFAULT now(),
                        direction text NOT NULL CHECK (direction IN ('in', 'out', 'local')),
                        payload jsonb NOT NULL,
                        PRIMARY KEY (session_id, sequence)
                    )
                    """.formatted(schema, schema));
        }
    }

    /** Caller holds the common session lease and transaction; native files are independent. */
    public static void deleteContents(Connection connection, String schema, UUID id) throws Exception {
        if (!schema.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Invalid schema.");
        boolean receiptsExist;
        try (PreparedStatement statement = connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            statement.setQueryTimeout(15);
            statement.setString(1, schema + ".codex_http_command");
            try (ResultSet result = statement.executeQuery()) { result.next(); receiptsExist = result.getBoolean(1); }
        }
        for (String table : List.of("codex_http_command", "codex_event", "codex_session")) {
            if (table.equals("codex_http_command") && !receiptsExist) continue;
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + schema + "." + table + " WHERE session_id = ?")) {
                statement.setQueryTimeout(15);
                statement.setObject(1, id);
                statement.executeUpdate();
            }
        }
    }

    public UUID create(ProjectCatalog expected, UUID projectId, String name, String directory,
                       CodexConfig config) throws Exception {
        return insert(expected, projectId, name, directory, config, null).sessionId();
    }

    /** Atomically adopts a saved native thread, including its complete display history. */
    public Imported importThread(ProjectCatalog expected, UUID projectId, String name, String directory,
                                 CodexConfig config, JsonNode thread) throws Exception {
        CodexHistory.validateThread(thread);
        String title = name == null || name.isBlank() ? CodexHistory.title(thread) : name;
        String cwd = directory == null || directory.isBlank() ? thread.path("cwd").asText() : directory;
        return insert(expected, projectId, title, cwd, config, thread);
    }

    private Imported insert(ProjectCatalog expected, UUID projectId, String name, String directory,
                            CodexConfig config, JsonNode thread) throws Exception {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Enter a session name.");
        String normalized = SessionDirectory.require(directory).toString();
        config.validate();
        UUID id = UUID.randomUUID();
        try (Connection connection = database.openConnection()) {
            connection.setAutoCommit(false);
            try {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET LOCAL lock_timeout = '5s'");
                    statement.execute("LOCK TABLE " + schema + ".project, " + schema
                            + ".prompt_library IN SHARE ROW EXCLUSIVE MODE");
                }
                if (thread != null) {
                    NativeSession existing = nativeSession(connection, thread.path("id").asText());
                    if (existing != null) {
                        Imported result = alreadyImported(existing, projectId);
                        connection.commit();
                        return result;
                    }
                }
                checkDefaults(connection, expected, projectId);
                SessionStore.insert(connection, schema, id, projectId, name, AI, AGENT, normalized);
                ObjectNode draft = JSON.createObjectNode().put("text", thread == null ? config.initialPrompt : "");
                draft.putArray("files");
                try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + schema
                        + ".codex_session (session_id, config, draft, thread_id, native_session_id, thread_snapshot, next_event_number)"
                        + " VALUES (?, ?::jsonb, ?::jsonb, ?, ?, ?::jsonb, ?)")) {
                    statement.setQueryTimeout(15);
                    statement.setObject(1, id);
                    statement.setString(2, JSON.writeValueAsString(config));
                    statement.setString(3, draft.toString());
                    statement.setString(4, thread == null ? null : thread.path("id").asText());
                    statement.setString(5, thread == null ? null : thread.path("sessionId").asText(null));
                    statement.setString(6, thread == null ? null : thread.toString());
                    statement.setLong(7, thread == null ? 1 : 2);
                    statement.executeUpdate();
                }
                if (thread != null) {
                    ObjectNode payload = JSON.createObjectNode().put("method", "ucai/thread");
                    payload.set("params", thread);
                    try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + schema
                            + ".codex_event (session_id, sequence, direction, payload) VALUES (?, 1, 'local', ?::jsonb)")) {
                        statement.setQueryTimeout(15);
                        statement.setObject(1, id);
                        statement.setString(2, payload.toString());
                        statement.executeUpdate();
                    }
                }
                connection.commit();
                return new Imported(id, true);
            } catch (Exception error) {
                connection.rollback();
                throw error;
            }
        }
    }

    private void checkDefaults(Connection connection, ProjectCatalog expected, UUID projectId) throws Exception {
        ProjectCatalog current = projects.read(connection);
        if (!current.projects.containsKey(projectId)) throw new IllegalArgumentException("Project does not exist.");
        if (current.isArchived(projectId)) throw new IllegalArgumentException("Restore the project before creating a session.");
        if (current.promptRevision != expected.promptRevision)
            throw new IllegalStateException("Project defaults changed. Refresh and reopen the session dialog.");
        for (Project ancestor : current.lineage(projectId)) {
            Project old = expected.projects.get(ancestor.id);
            if (old == null || old.revision != ancestor.revision)
                throw new IllegalStateException("Project changed. Refresh and reopen the session dialog.");
        }
    }

    public static Imported alreadyImported(NativeSession existing, UUID projectId) {
        if (!existing.projectId().equals(projectId))
            throw new IllegalStateException("This Codex thread already belongs to UCAI session " + existing.sessionId()
                    + " in project " + existing.projectId() + ". Open that session instead.");
        return new Imported(existing.sessionId(), false);
    }

    public NativeSession nativeSession(String threadId) throws Exception {
        CodexHistory.validateId(threadId);
        try (Connection connection = database.openConnection()) { return nativeSession(connection, threadId); }
    }

    private NativeSession nativeSession(Connection connection, String threadId) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("SELECT c.session_id, s.project_id FROM "
                + schema + ".codex_session c JOIN " + schema + ".session s ON s.id = c.session_id WHERE c.thread_id = ?")) {
            statement.setQueryTimeout(15);
            statement.setString(1, threadId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? new NativeSession(rows.getObject(1, UUID.class), rows.getObject(2, UUID.class)) : null;
            }
        }
    }

    public java.util.Map<String, NativeSession> nativeSessions(List<String> threadIds) throws Exception {
        java.util.Map<String, NativeSession> result = new java.util.HashMap<>();
        if (threadIds.isEmpty()) return result;
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT c.thread_id, c.session_id, s.project_id FROM "
                     + schema + ".codex_session c JOIN " + schema + ".session s ON s.id = c.session_id WHERE c.thread_id = ANY (?)")) {
            statement.setQueryTimeout(15);
            java.sql.Array ids = connection.createArrayOf("text", threadIds.toArray(new String[0]));
            try {
                statement.setArray(1, ids);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) result.put(rows.getString(1),
                            new NativeSession(rows.getObject(2, UUID.class), rows.getObject(3, UUID.class)));
                }
            } finally { ids.free(); }
        }
        return result;
    }

    public Data load(UUID id) throws Exception {
        Session session = sessions().load(id);
        if (!AI.equals(session.ai()) || !AGENT.equals(session.agentType()))
            throw new IllegalArgumentException("Unsupported session agent: " + session.ai() + " / " + session.agentType());
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + schema + ".codex_session WHERE session_id = ?")) {
            statement.setQueryTimeout(15);
            statement.setObject(1, id);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("Codex session contents are missing.");
                String snapshot = result.getString("thread_snapshot");
                CodexConfig config = JSON.readValue(result.getString("config"), CodexConfig.class);
                config.validate();
                JsonNode draft = JSON.readTree(result.getString("draft"));
                validateDraft(draft);
                return new Data(session, config,
                        result.getString("thread_id"), result.getString("native_session_id"),
                        draft, snapshot == null ? null : JSON.readTree(snapshot),
                        result.getLong("revision"));
            }
        }
    }

    public void saveConfig(UUID id, long revision, CodexConfig config) throws Exception {
        config.validate();
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                     + ".codex_session SET config = ?::jsonb, revision = revision + 1 WHERE session_id = ? AND revision = ?")) {
            statement.setQueryTimeout(15);
            statement.setString(1, JSON.writeValueAsString(config));
            statement.setObject(2, id);
            statement.setLong(3, revision);
            if (statement.executeUpdate() != 1) throw new IllegalStateException("Session settings changed. Reopen Properties.");
        }
    }

    public static void validateDraft(JsonNode draft) {
        if (draft == null || !draft.isObject() || !draft.path("text").isTextual() || !draft.path("files").isArray())
            throw new IllegalArgumentException("A draft must contain text and an array of file paths.");
        for (JsonNode file : draft.path("files"))
            if (!file.isTextual() || !Path.of(file.textValue()).isAbsolute())
                throw new IllegalArgumentException("Draft attachments must be absolute paths.");
    }

    public void saveDraft(UUID id, JsonNode draft) throws Exception {
        validateDraft(draft);
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                     + ".codex_session SET draft = ?::jsonb WHERE session_id = ?")) {
            statement.setQueryTimeout(15);
            statement.setString(1, draft.toString());
            statement.setObject(2, id);
            if (statement.executeUpdate() != 1) throw new IllegalArgumentException("Session no longer exists.");
        }
    }

    /** Serial event numbers are allocated under the session row lock in the same transaction as the insert. */
    public long append(UUID id, String direction, JsonNode payload) throws Exception {
        return appendBatch(id, List.of(new Write(direction, payload)));
    }

    public long appendBatch(UUID id, List<Write> events) throws Exception {
        if (events.isEmpty()) throw new IllegalArgumentException("Empty event batch.");
        try (Connection connection = database.openConnection()) {
            connection.setAutoCommit(false);
            try {
                long first;
                try (PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                        + ".codex_session SET next_event_number = next_event_number + ? WHERE session_id = ?"
                        + " RETURNING next_event_number - ?")) {
                    statement.setQueryTimeout(15);
                    statement.setInt(1, events.size());
                    statement.setObject(2, id);
                    statement.setInt(3, events.size());
                    try (ResultSet result = statement.executeQuery()) {
                        if (!result.next()) throw new IllegalArgumentException("Session no longer exists.");
                        first = result.getLong(1);
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + schema
                        + ".codex_event (session_id, sequence, direction, payload) VALUES (?, ?, ?, ?::jsonb)")) {
                    statement.setQueryTimeout(15);
                    long next = first;
                    for (Write event : events) {
                        statement.setObject(1, id);
                        statement.setLong(2, next++);
                        statement.setString(3, event.direction());
                        statement.setString(4, event.payload().toString());
                        statement.addBatch();
                    }
                    statement.executeBatch();
                }
                connection.commit();
                return first;
            } catch (Exception error) {
                connection.rollback();
                throw error;
            }
        }
    }

    public List<Event> events(UUID id, long after, int limit) throws Exception {
        List<Event> events = new ArrayList<>();
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT sequence, created_at, direction, payload::text FROM "
                     + schema + ".codex_event WHERE session_id = ? AND sequence > ? ORDER BY sequence LIMIT ?")) {
            statement.setQueryTimeout(15);
            statement.setObject(1, id);
            statement.setLong(2, after);
            statement.setInt(3, Math.min(1000, Math.max(1, limit)));
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) events.add(new Event(result.getLong(1), result.getTimestamp(2).toInstant(),
                        result.getString(3), JSON.readTree(result.getString(4))));
            }
        }
        return events;
    }

    public void saveThread(UUID id, JsonNode thread) throws Exception {
        String threadId = thread.path("id").asText();
        if (threadId.isBlank()) throw new IllegalStateException("Codex did not return a thread id.");
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                     + ".codex_session SET thread_id = ?, native_session_id = COALESCE(?, native_session_id), thread_snapshot = ?::jsonb"
                     + " WHERE session_id = ? AND (thread_id IS NULL OR thread_id = ?)")) {
            statement.setQueryTimeout(15);
            statement.setString(1, threadId);
            statement.setString(2, thread.path("sessionId").asText(null));
            statement.setString(3, thread.toString());
            statement.setObject(4, id);
            statement.setString(5, threadId);
            if (statement.executeUpdate() != 1) throw new IllegalStateException("Refusing to replace this session's native Codex thread.");
        }
    }

    public void state(UUID id, String state) throws Exception {
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                     + ".session SET state = ?, updated_at = now() WHERE id = ?")) {
            statement.setQueryTimeout(15);
            statement.setString(1, state);
            statement.setObject(2, id);
            statement.executeUpdate();
        }
    }

    public Connection acquire(UUID id) throws Exception { return sessions().acquire(id); }

}
