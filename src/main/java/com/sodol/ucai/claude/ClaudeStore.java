package com.sodol.ucai.claude;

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

/** Claude configuration, reserved native identity, drafts and original protocol events. */
public final class ClaudeStore {
    public static final String AI = "anthropic";
    public static final String AGENT = "claude-code";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ProjectStore projects;
    private final UcaiDatabase database;
    private final String schema;

    public record Data(Session session, ClaudeConfig config, String nativeSessionId, boolean resumeRequired,
                       JsonNode draft, long revision) implements SessionData {
        @Override public String nativeId() { return nativeSessionId; }
        @Override public Data withSession(Session value) {
            return new Data(value, config, nativeSessionId, resumeRequired, draft, revision);
        }
    }
    public record Event(long sequence, Instant time, String direction, JsonNode payload) { }
    public record Write(String direction, JsonNode payload) { }

    public ClaudeStore(ProjectStore projects) {
        this.projects = projects;
        database = projects.database();
        schema = projects.schema();
    }
    public SessionStore sessions() { return new SessionStore(database, schema); }

    public static void initialize(Connection connection, String schema) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(20);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s.claude_session (
                        session_id uuid PRIMARY KEY REFERENCES %s.session(id) ON DELETE RESTRICT,
                        schema_version integer NOT NULL DEFAULT 1 CHECK (schema_version = 1),
                        config jsonb NOT NULL CHECK (jsonb_typeof(config) = 'object'),
                        native_session_id text UNIQUE,
                        resume_required boolean NOT NULL DEFAULT false,
                        draft jsonb NOT NULL DEFAULT '{"text":"","files":[]}'::jsonb,
                        next_event_number bigint NOT NULL DEFAULT 1,
                        revision bigint NOT NULL DEFAULT 1,
                        CHECK (NOT resume_required OR native_session_id IS NOT NULL)
                    )
                    """.formatted(schema, schema));
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s.claude_event (
                        session_id uuid NOT NULL REFERENCES %s.claude_session(session_id) ON DELETE RESTRICT,
                        sequence bigint NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
                        direction text NOT NULL CHECK (direction IN ('in', 'out', 'local')),
                        payload jsonb NOT NULL, PRIMARY KEY (session_id, sequence)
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
            statement.setString(1, schema + ".claude_http_command");
            try (ResultSet result = statement.executeQuery()) { result.next(); receiptsExist = result.getBoolean(1); }
        }
        for (String table : List.of("claude_http_command", "claude_event", "claude_session")) {
            if (table.equals("claude_http_command") && !receiptsExist) continue;
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + schema + "." + table + " WHERE session_id = ?")) {
                statement.setQueryTimeout(15);
                statement.setObject(1, id);
                statement.executeUpdate();
            }
        }
    }

    public UUID create(ProjectCatalog expected, UUID projectId, String name, String directory, ClaudeConfig config) throws Exception {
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
                        + ".claude_session (session_id, config, draft) VALUES (?, ?::jsonb, ?::jsonb)")) {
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
            throw new IllegalArgumentException("Session does not use Claude Code.");
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + schema + ".claude_session WHERE session_id = ?")) {
            statement.setQueryTimeout(15);
            statement.setObject(1, id);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new IllegalArgumentException("Claude session contents are missing.");
                ClaudeConfig config = JSON.readValue(row.getString("config"), ClaudeConfig.class);
                config.validate();
                JsonNode draft = JSON.readTree(row.getString("draft"));
                validateDraft(draft);
                return new Data(session, config, row.getString("native_session_id"), row.getBoolean("resume_required"),
                        draft, row.getLong("revision"));
            }
        }
    }

    /** Allocate before native startup so an uncertain submission can only resume this identity. */
    public String reserveNativeId(UUID id) throws Exception {
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                     + ".claude_session SET native_session_id = COALESCE(native_session_id, ?) WHERE session_id = ? RETURNING native_session_id")) {
            statement.setQueryTimeout(15);
            statement.setString(1, UUID.randomUUID().toString());
            statement.setObject(2, id);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new IllegalArgumentException("Session no longer exists.");
                return row.getString(1);
            }
        }
    }

    public void confirmNativeId(UUID id, String nativeId) throws Exception {
        String expected = load(id).nativeSessionId();
        if (nativeId == null || nativeId.isBlank() || !nativeId.equals(expected))
            throw new IllegalStateException("Refusing to replace this session's native Claude conversation.");
    }

    /** Persist before writing any user input. Failure to resume is reported; no replacement or replay. */
    public void requireResume(UUID id) throws Exception {
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                     + ".claude_session SET resume_required = true WHERE session_id = ? AND native_session_id IS NOT NULL")) {
            statement.setQueryTimeout(15);
            statement.setObject(1, id);
            if (statement.executeUpdate() != 1) throw new IllegalStateException("Claude native identity was not reserved.");
        }
    }

    public void saveConfig(UUID id, long revision, ClaudeConfig config) throws Exception {
        config.validate();
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                     + ".claude_session SET config = ?::jsonb, revision = revision + 1 WHERE session_id = ? AND revision = ?")) {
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
                     + ".claude_session SET draft = ?::jsonb WHERE session_id = ?")) {
            statement.setQueryTimeout(15);
            statement.setString(1, draft.toString());
            statement.setObject(2, id);
            if (statement.executeUpdate() != 1) throw new IllegalArgumentException("Session no longer exists.");
        }
    }

    /**
     * The payload as jsonb accepts it: PostgreSQL stores no U+0000 inside a jsonb string, and a tool
     * result that read a binary file as text carries them, so each one becomes U+FFFD. The payload is
     * returned unchanged when it holds none, which is every ordinary event.
     */
    static JsonNode storable(JsonNode payload) {
        if (payload == null || !containsNul(payload)) return payload;
        return withoutNul(payload.deepCopy());
    }
    private static boolean containsNul(JsonNode node) {
        if (node.isTextual()) return node.textValue().indexOf('\0') >= 0;
        if (node.isObject()) {
            for (var field = node.fields(); field.hasNext(); ) {
                var entry = field.next();
                if (entry.getKey().indexOf('\0') >= 0 || containsNul(entry.getValue())) return true;
            }
        } else if (node.isArray()) {
            for (JsonNode item : node) if (containsNul(item)) return true;
        }
        return false;
    }
    private static JsonNode withoutNul(JsonNode node) {
        if (node.isTextual()) return node.textValue().indexOf('\0') < 0 ? node
                : com.fasterxml.jackson.databind.node.TextNode.valueOf(node.textValue().replace('\0', '\uFFFD'));
        if (node instanceof ObjectNode object) {
            ObjectNode result = JSON.createObjectNode();
            for (var field = object.fields(); field.hasNext(); ) {
                var entry = field.next();
                result.set(entry.getKey().replace('\0', '\uFFFD'), withoutNul(entry.getValue()));
            }
            return result;
        }
        if (node instanceof com.fasterxml.jackson.databind.node.ArrayNode array) {
            for (int index = 0; index < array.size(); index++) array.set(index, withoutNul(array.get(index)));
        }
        return node;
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
                        + ".claude_session SET next_event_number = next_event_number + ? WHERE session_id = ?"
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
                        + ".claude_event (session_id, sequence, direction, payload) VALUES (?, ?, ?, ?::jsonb)")) {
                    statement.setQueryTimeout(15);
                    long next = first;
                    for (Write event : events) {
                        statement.setObject(1, id);
                        statement.setLong(2, next++);
                        statement.setString(3, event.direction());
                        statement.setString(4, storable(event.payload()).toString());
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
                     + schema + ".claude_event WHERE session_id = ? AND sequence > ? ORDER BY sequence LIMIT ?")) {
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
