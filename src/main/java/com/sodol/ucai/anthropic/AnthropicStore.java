package com.sodol.ucai.anthropic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.db.UcaiDatabase;
import com.sodol.ucai.project.Project;
import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.project.ProjectStore;
import com.sodol.ucai.session.Session;
import com.sodol.ucai.session.SessionData;
import com.sodol.ucai.session.SessionDirectory;
import com.sodol.ucai.session.SessionStore;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Anthropic API configuration, drafts and ordered events. The events are the conversation itself:
 * the API is stateless, so every request is rebuilt from the saved message events.
 */
public final class AnthropicStore {
    public static final String AI = "anthropic";
    public static final String AGENT = "anthropic-api";
    /** Events that form the model-visible conversation, in order. */
    public static final List<String> HISTORY_METHODS = List.of("ucai/submission", "anthropic/message", "anthropic/toolResult");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ProjectStore projects;
    private final UcaiDatabase database;
    private final String schema;

    public record Data(Session session, AnthropicConfig config, JsonNode draft, long revision) implements SessionData {
        @Override public String nativeId() { return null; }
        @Override public Data withSession(Session value) { return new Data(value, config, draft, revision); }
    }
    public record Event(long sequence, Instant time, String direction, JsonNode payload) { }
    public record Write(String direction, JsonNode payload) { }

    public AnthropicStore(ProjectStore projects) {
        this.projects = projects;
        database = projects.database();
        schema = projects.schema();
    }
    public SessionStore sessions() { return new SessionStore(database, schema); }

    public static void initialize(Connection connection, String schema) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(20);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s.anthropic_session (
                        session_id uuid PRIMARY KEY REFERENCES %s.session(id) ON DELETE RESTRICT,
                        schema_version integer NOT NULL DEFAULT 1 CHECK (schema_version = 1),
                        config jsonb NOT NULL CHECK (jsonb_typeof(config) = 'object'),
                        draft jsonb NOT NULL DEFAULT '{"text":"","files":[]}'::jsonb,
                        next_event_number bigint NOT NULL DEFAULT 1,
                        revision bigint NOT NULL DEFAULT 1
                    )
                    """.formatted(schema, schema));
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s.anthropic_event (
                        session_id uuid NOT NULL REFERENCES %s.anthropic_session(session_id) ON DELETE RESTRICT,
                        sequence bigint NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
                        direction text NOT NULL CHECK (direction IN ('in', 'out', 'local')),
                        payload jsonb NOT NULL, PRIMARY KEY (session_id, sequence)
                    )
                    """.formatted(schema, schema));
        }
    }

    /** Caller holds the common session lease and transaction. */
    public static void deleteContents(Connection connection, String schema, UUID id) throws Exception {
        if (!schema.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Invalid schema.");
        boolean receiptsExist;
        try (PreparedStatement statement = connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            statement.setQueryTimeout(15);
            statement.setString(1, schema + ".anthropic_http_command");
            try (ResultSet result = statement.executeQuery()) { result.next(); receiptsExist = result.getBoolean(1); }
        }
        for (String table : List.of("anthropic_http_command", "anthropic_event", "anthropic_session")) {
            if (table.equals("anthropic_http_command") && !receiptsExist) continue;
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + schema + "." + table + " WHERE session_id = ?")) {
                statement.setQueryTimeout(15);
                statement.setObject(1, id);
                statement.executeUpdate();
            }
        }
    }

    public UUID create(ProjectCatalog expected, UUID projectId, String name, String directory, AnthropicConfig config) throws Exception {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Enter a session name.");
        String cwd = SessionDirectory.require(directory).toString();
        config.validate();
        UUID id = UUID.randomUUID();
        try (Connection connection = database.openConnection()) {
            connection.setAutoCommit(false);
            try {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET LOCAL lock_timeout = '5s'");
                    statement.execute("LOCK TABLE " + schema + ".project, " + schema + ".prompt_library IN SHARE ROW EXCLUSIVE MODE");
                }
                checkDefaults(connection, expected, projectId);
                SessionStore.insert(connection, schema, id, projectId, name, AI, AGENT, cwd);
                ObjectNode draft = JSON.createObjectNode().put("text", config.initialPrompt);
                draft.putArray("files");
                try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + schema
                        + ".anthropic_session (session_id, config, draft) VALUES (?, ?::jsonb, ?::jsonb)")) {
                    statement.setQueryTimeout(15);
                    statement.setObject(1, id);
                    statement.setString(2, JSON.writeValueAsString(config));
                    statement.setString(3, draft.toString());
                    statement.executeUpdate();
                }
                connection.commit();
                return id;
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

    public Data load(UUID id) throws Exception {
        Session session = sessions().load(id);
        if (!AI.equals(session.ai()) || !AGENT.equals(session.agentType()))
            throw new IllegalArgumentException("Session does not use the Anthropic API.");
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + schema + ".anthropic_session WHERE session_id = ?")) {
            statement.setQueryTimeout(15);
            statement.setObject(1, id);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new IllegalArgumentException("Anthropic session contents are missing.");
                AnthropicConfig config = JSON.readValue(row.getString("config"), AnthropicConfig.class);
                config.validate();
                JsonNode draft = JSON.readTree(row.getString("draft"));
                validateDraft(draft);
                return new Data(session, config, draft, row.getLong("revision"));
            }
        }
    }

    public void saveConfig(UUID id, long revision, AnthropicConfig config) throws Exception {
        config.validate();
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                     + ".anthropic_session SET config = ?::jsonb, revision = revision + 1 WHERE session_id = ? AND revision = ?")) {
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
                     + ".anthropic_session SET draft = ?::jsonb WHERE session_id = ?")) {
            statement.setQueryTimeout(15);
            statement.setString(1, draft.toString());
            statement.setObject(2, id);
            if (statement.executeUpdate() != 1) throw new IllegalArgumentException("Session no longer exists.");
        }
    }

    /** Serial event numbers are allocated under the session row lock in the same transaction as the insert. */
    public long appendBatch(UUID id, List<Write> events) throws Exception {
        if (events.isEmpty()) throw new IllegalArgumentException("Empty event batch.");
        try (Connection connection = database.openConnection()) {
            connection.setAutoCommit(false);
            try {
                long first;
                try (PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                        + ".anthropic_session SET next_event_number = next_event_number + ? WHERE session_id = ?"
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
                        + ".anthropic_event (session_id, sequence, direction, payload) VALUES (?, ?, ?, ?::jsonb)")) {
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
        return select(id, after, limit, false);
    }

    /** The model-visible conversation, without streaming events and diagnostics. */
    public List<Event> history(UUID id) throws Exception {
        List<Event> result = new ArrayList<>();
        long after = 0;
        while (true) {
            List<Event> page = select(id, after, 1000, true);
            result.addAll(page);
            if (page.size() < 1000) return result;
            after = page.get(page.size() - 1).sequence();
        }
    }

    private List<Event> select(UUID id, long after, int limit, boolean historyOnly) throws Exception {
        List<Event> events = new ArrayList<>();
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT sequence, created_at, direction, payload::text FROM "
                     + schema + ".anthropic_event WHERE session_id = ? AND sequence > ?"
                     + (historyOnly ? " AND payload->>'method' IN ('ucai/submission', 'anthropic/message', 'anthropic/toolResult')" : "")
                     + " ORDER BY sequence LIMIT ?")) {
            statement.setQueryTimeout(30);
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
