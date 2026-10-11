package com.sodol.ucai.codex_terminal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.db.UcaiDatabase;
import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.project.ProjectStore;
import com.sodol.ucai.session.Session;
import com.sodol.ucai.session.SessionData;
import com.sodol.ucai.session.SessionDirectory;
import com.sodol.ucai.session.SessionStore;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Durable state for an interactive Codex CLI session: its launch configuration, the native session
 * id Codex assigned, and the transcript.
 *
 * <p>Codex owns the rollout file, but UCAI keeps its own copy of the conversation here, so the
 * transcript survives the rollout being rotated, pruned or written to a different Codex home.
 * {@code rollout_offset} is the byte cursor already consumed from that file, so following resumes
 * exactly where it stopped and an entry is never stored twice.</p>
 */
public final class CodexTerminalStore {
    public static final String AI = "openai";
    public static final String AGENT = "codex-terminal";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ProjectStore projects;
    private final UcaiDatabase database;
    private final String schema;

    public record Data(Session session, CodexTerminalConfig config, String nativeSessionId,
                       String rolloutFile, long rolloutOffset, JsonNode draft, long revision) implements SessionData {
        @Override public String nativeId() { return nativeSessionId; }
        @Override public Data withSession(Session value) {
            return new Data(value, config, nativeSessionId, rolloutFile, rolloutOffset, draft, revision);
        }
    }
    /** One stored transcript entry, in the shape HR's rollout parser produces. */
    public record Event(long sequence, Instant time, JsonNode payload) { }

    public CodexTerminalStore(ProjectStore projects) {
        this.projects = projects;
        database = projects.database();
        schema = projects.schema();
    }

    public SessionStore sessions() { return new SessionStore(database, schema); }
    public Connection acquire(UUID id) throws Exception { return sessions().acquire(id); }

    public static void initialize(Connection connection, String schema) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(20);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s.codex_terminal_session (
                        session_id uuid PRIMARY KEY REFERENCES %s.session(id) ON DELETE RESTRICT,
                        schema_version integer NOT NULL DEFAULT 1 CHECK (schema_version = 1),
                        config jsonb NOT NULL CHECK (jsonb_typeof(config) = 'object'),
                        native_session_id text,
                        rollout_file text,
                        rollout_offset bigint NOT NULL DEFAULT 0 CHECK (rollout_offset >= 0),
                        draft jsonb NOT NULL DEFAULT '{"text":"","files":[]}'::jsonb,
                        next_event_number bigint NOT NULL DEFAULT 1,
                        revision bigint NOT NULL DEFAULT 1
                    )
                    """.formatted(schema, schema));
            statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS codex_terminal_native ON "
                    + schema + ".codex_terminal_session (native_session_id) WHERE native_session_id IS NOT NULL");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s.codex_terminal_event (
                        session_id uuid NOT NULL REFERENCES %s.codex_terminal_session(session_id) ON DELETE RESTRICT,
                        sequence bigint NOT NULL,
                        created_at timestamptz NOT NULL DEFAULT now(),
                        payload jsonb NOT NULL,
                        PRIMARY KEY (session_id, sequence)
                    )
                    """.formatted(schema, schema));
        }
    }

    /** Caller holds the common session lease and transaction; the rollout file is Codex's own. */
    public static void deleteContents(Connection connection, String schema, UUID id) throws Exception {
        if (!schema.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Invalid schema.");
        for (String table : List.of("codex_terminal_event", "codex_terminal_session")) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + schema + "." + table + " WHERE session_id = ?")) {
                statement.setQueryTimeout(15);
                statement.setObject(1, id);
                statement.executeUpdate();
            }
        }
    }

    public UUID create(ProjectCatalog expected, UUID projectId, String name, String directory,
                       CodexTerminalConfig config) throws Exception {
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
                SessionStore.insert(connection, schema, id, projectId, name, AI, AGENT, normalized);
                // The prompt is a launch argument, not a draft: the CLI receives it on the command line.
                ObjectNode draft = JSON.createObjectNode().put("text", "");
                draft.putArray("files");
                try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + schema
                        + ".codex_terminal_session (session_id, config, draft) VALUES (?, ?::jsonb, ?::jsonb)")) {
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

    public Data load(UUID id) throws Exception {
        Session session = sessions().load(id);
        if (!AI.equals(session.ai()) || !AGENT.equals(session.agentType()))
            throw new IllegalArgumentException("Unsupported session agent: " + session.ai() + " / " + session.agentType());
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT * FROM " + schema + ".codex_terminal_session WHERE session_id = ?")) {
            statement.setQueryTimeout(15);
            statement.setObject(1, id);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("Codex terminal session contents are missing.");
                CodexTerminalConfig config = JSON.readValue(result.getString("config"), CodexTerminalConfig.class);
                config.validate();
                JsonNode draft = JSON.readTree(result.getString("draft"));
                return new Data(session, config, result.getString("native_session_id"),
                        result.getString("rollout_file"), result.getLong("rollout_offset"),
                        draft, result.getLong("revision"));
            }
        }
    }

    public void saveConfig(UUID id, long revision, CodexTerminalConfig config) throws Exception {
        config.validate();
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                     + ".codex_terminal_session SET config = ?::jsonb, revision = revision + 1"
                     + " WHERE session_id = ? AND revision = ?")) {
            statement.setQueryTimeout(15);
            statement.setString(1, JSON.writeValueAsString(config));
            statement.setObject(2, id);
            statement.setLong(3, revision);
            if (statement.executeUpdate() != 1) throw new IllegalStateException("Session settings changed. Reopen Properties.");
        }
    }

    /** Records the rollout Codex chose for this session. Never replaces one already adopted. */
    public void adoptRollout(UUID id, String nativeSessionId, String rolloutFile) throws Exception {
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                     + ".codex_terminal_session SET native_session_id = ?, rollout_file = ?"
                     + " WHERE session_id = ? AND native_session_id IS NULL")) {
            statement.setQueryTimeout(15);
            statement.setString(1, nativeSessionId);
            statement.setString(2, rolloutFile);
            statement.setObject(3, id);
            statement.executeUpdate();
        }
    }

    /**
     * Appends parsed transcript entries and advances the rollout cursor in one transaction, so a
     * failure part way through never leaves the cursor past entries that were not stored.
     */
    public void append(UUID id, List<JsonNode> entries, long nextOffset) throws Exception {
        try (Connection connection = database.openConnection()) {
            connection.setAutoCommit(false);
            try {
                long next;
                try (PreparedStatement statement = connection.prepareStatement("SELECT next_event_number FROM "
                        + schema + ".codex_terminal_session WHERE session_id = ? FOR UPDATE")) {
                    statement.setQueryTimeout(15);
                    statement.setObject(1, id);
                    try (ResultSet result = statement.executeQuery()) {
                        if (!result.next()) throw new IllegalStateException("Codex terminal session is missing.");
                        next = result.getLong(1);
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + schema
                        + ".codex_terminal_event (session_id, sequence, payload) VALUES (?, ?, ?::jsonb)")) {
                    statement.setQueryTimeout(15);
                    for (JsonNode entry : entries) {
                        statement.setObject(1, id);
                        statement.setLong(2, next++);
                        statement.setString(3, entry.toString());
                        statement.addBatch();
                    }
                    statement.executeBatch();
                }
                try (PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                        + ".codex_terminal_session SET next_event_number = ?, rollout_offset = ? WHERE session_id = ?")) {
                    statement.setQueryTimeout(15);
                    statement.setLong(1, next);
                    statement.setLong(2, nextOffset);
                    statement.setObject(3, id);
                    statement.executeUpdate();
                }
                connection.commit();
            } catch (Exception error) {
                connection.rollback();
                throw error;
            }
        }
    }

    public List<Event> events(UUID id, long after, int limit) throws Exception {
        List<Event> result = new ArrayList<>();
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT sequence, created_at, payload FROM "
                     + schema + ".codex_terminal_event WHERE session_id = ? AND sequence > ? ORDER BY sequence LIMIT ?")) {
            statement.setQueryTimeout(15);
            statement.setObject(1, id);
            statement.setLong(2, after);
            statement.setInt(3, limit);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next())
                    result.add(new Event(rows.getLong("sequence"), rows.getTimestamp("created_at").toInstant(),
                            JSON.readTree(rows.getString("payload"))));
            }
        }
        return result;
    }

    public void saveDraft(UUID id, JsonNode draft) throws Exception {
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                     + ".codex_terminal_session SET draft = ?::jsonb WHERE session_id = ?")) {
            statement.setQueryTimeout(15);
            statement.setString(1, draft.toString());
            statement.setObject(2, id);
            statement.executeUpdate();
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
}
