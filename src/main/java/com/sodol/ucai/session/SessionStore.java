package com.sodol.ucai.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.db.UcaiDatabase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.invoke.MethodHandles;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Common session metadata. Does not own messages, tools or native agent state.
 * Sessions form a tree through branches: a branch is a session made from a point in its parent's
 * conversation. Archiving a session archives its branches; deleting it deletes them.
 */
public final class SessionStore {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();
    private final UcaiDatabase database;
    private final String schema;

    public SessionStore(UcaiDatabase database, String schema) {
        if (!schema.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Invalid schema.");
        this.database = database;
        this.schema = schema;
    }

    public static void initialize(Connection connection, String schema) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(20);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s.session (
                        id uuid PRIMARY KEY,
                        project_id uuid NOT NULL REFERENCES %s.project(id) ON DELETE RESTRICT,
                        number integer NOT NULL CHECK (number > 0),
                        name text NOT NULL CHECK (length(btrim(name)) > 0),
                        ai text NOT NULL, agent_type text NOT NULL,
                        working_directory text NOT NULL,
                        state text NOT NULL DEFAULT 'idle',
                        archived boolean NOT NULL DEFAULT false,
                        created_at timestamptz NOT NULL DEFAULT now(),
                        updated_at timestamptz NOT NULL DEFAULT now(),
                        revision bigint NOT NULL DEFAULT 1,
                        UNIQUE (project_id, number)
                    )
                    """.formatted(schema, schema));
            // Branches. Checked first rather than ADD COLUMN IF NOT EXISTS, which may repeat the
            // constraint on every start. RESTRICT: deleting a session deletes its branches first, explicitly.
            boolean branches;
            try (PreparedStatement exists = connection.prepareStatement("SELECT 1 FROM information_schema.columns"
                    + " WHERE table_schema = ? AND table_name = 'session' AND column_name = 'parent_session_id'")) {
                exists.setQueryTimeout(15);
                exists.setString(1, schema);
                try (ResultSet result = exists.executeQuery()) { branches = result.next(); }
            }
            if (!branches) {
                statement.execute("ALTER TABLE " + schema + ".session ADD COLUMN parent_session_id uuid"
                        + " REFERENCES " + schema + ".session(id) ON DELETE RESTRICT");
                statement.execute("ALTER TABLE " + schema + ".session ADD COLUMN branch_sequence bigint");
            }
            statement.execute("CREATE INDEX IF NOT EXISTS session_parent ON " + schema + ".session (parent_session_id)");
        }
    }

    /** Caller holds the project catalog lock and owns the encompassing agent-creation transaction. */
    public static void insert(Connection connection, String schema, UUID id, UUID projectId, String name,
                              String ai, String agentType, String workingDirectory) throws Exception {
        int number;
        try (PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                + ".project SET next_session_number = next_session_number + 1, revision = revision + 1,"
                + " updated_at = now() WHERE id = ? RETURNING next_session_number - 1")) {
            statement.setObject(1, projectId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("Project no longer exists.");
                number = result.getInt(1);
            }
        }
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + schema
                + ".session (id, project_id, number, name, ai, agent_type, working_directory) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setObject(2, projectId);
            statement.setInt(3, number);
            statement.setString(4, name.trim());
            statement.setString(5, ai);
            statement.setString(6, agentType);
            statement.setString(7, workingDirectory);
            statement.executeUpdate();
        }
    }

    /**
     * Session rows with effective_archived: archived itself or under an archived parent session.
     * One pass down the session tree from its roots; moreCtes adds further ", name AS (...)" queries.
     */
    private String select(String moreCtes) {
        String table = schema + ".session";
        return "WITH RECURSIVE effective AS (SELECT id, archived FROM " + table + " WHERE parent_session_id IS NULL"
                + " UNION ALL SELECT c.id, c.archived OR e.archived FROM " + table + " c JOIN effective e ON c.parent_session_id = e.id)"
                + moreCtes + " SELECT s.*, effective.archived AS effective_archived FROM " + table
                + " s JOIN effective ON effective.id = s.id";
    }

    public List<Session> list() throws Exception {
        List<Session> sessions = new ArrayList<>();
        try (Connection connection = database.openConnection();
             Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(15);
            try (ResultSet result = statement.executeQuery(select("") + " ORDER BY s.project_id, s.number")) {
                while (result.next()) sessions.add(read(result));
            }
        }
        return List.copyOf(sessions);
    }

    public Session load(UUID id) throws Exception {
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement(select("") + " WHERE s.id = ?")) {
            statement.setQueryTimeout(15);
            statement.setObject(1, id);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("Session no longer exists.");
                return read(result);
            }
        }
    }

    /** The session and every branch below it, parents before their branches; empty when it does not exist. */
    private List<Session> subtree(Connection connection, UUID id) throws Exception {
        List<Session> sessions = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(select(", down AS (SELECT id, 0 AS depth FROM "
                + schema + ".session WHERE id = ? UNION ALL SELECT c.id, d.depth + 1 FROM " + schema
                + ".session c JOIN down d ON c.parent_session_id = d.id)")
                + " JOIN down ON down.id = s.id ORDER BY down.depth, s.number")) {
            statement.setQueryTimeout(15);
            statement.setObject(1, id);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) sessions.add(read(result));
            }
        }
        return sessions;
    }

    public void rename(UUID id, long revision, String name) throws Exception {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Enter a session name.");
        change(id, revision, "name", name.trim());
    }

    /**
     * Archives or restores a session, and with it every branch below it: a branch counts as archived
     * while any session above it is. A branch archived on its own stays archived when its parent is
     * restored. Restoring is refused while a session above is archived, as for projects.
     */
    public void archive(UUID id, long revision, boolean archived) throws Exception {
        try (Connection lease = database.openConnection()) {
            List<Session> tree = subtree(lease, id);
            if (tree.isEmpty()) throw new IllegalArgumentException("Session no longer exists.");
            for (Session session : tree) lock(lease, session);
            Session root = tree.get(0);
            if (!archived && root.parentId() != null && load(root.parentId()).effectiveArchived())
                throw new IllegalArgumentException("Restore the archived parent session first.");
            change(id, revision, "archived", archived);
        }
    }

    /** Deletes a session and every branch below it atomically, while excluding every native input owner. */
    public void delete(UUID id, long revision) throws Exception {
        try (Connection connection = database.openConnection()) {
            List<Session> tree = subtree(connection, id);
            if (tree.isEmpty()) throw new IllegalArgumentException("Session no longer exists.");
            for (Session session : tree) lock(connection, session);
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT revision FROM " + schema + ".session WHERE id = ? FOR UPDATE")) {
                    statement.setQueryTimeout(15);
                    statement.setObject(1, id);
                    try (ResultSet result = statement.executeQuery()) {
                        if (!result.next()) throw new IllegalArgumentException("Session no longer exists.");
                        if (result.getLong(1) != revision) throw new IllegalStateException("Session changed. Refresh before deleting.");
                    }
                }
                // Branches before their parents, so no row is left pointing at a deleted session.
                for (int i = tree.size() - 1; i >= 0; i--) {
                    Session session = tree.get(i);
                    AgentType.of(session).deleteContents(connection, schema, session.id());
                    try (PreparedStatement statement = connection.prepareStatement(
                            "DELETE FROM " + schema + ".session WHERE id = ?")) {
                        statement.setQueryTimeout(15);
                        statement.setObject(1, session.id());
                        if (statement.executeUpdate() != 1)
                            throw new IllegalStateException("Session changed. Refresh before deleting.");
                    }
                }
                connection.commit();
                log.debug("Deleted UCAI session {} with {} branches, agent={}, project={}", id, tree.size() - 1,
                        tree.get(0).agentType(), tree.get(0).projectId());
            } catch (Exception error) {
                connection.rollback();
                throw error;
            }
        }
    }

    /**
     * Branches a Claude API or Qwen session, whose saved events are its whole conversation: a new
     * session under the source, in its project and directory, with its current settings and a copy
     * of its events before the cut. beforeTurn is the submission to cut before; its text and
     * attachments become the branch's draft. Null copies the whole conversation, which needs the
     * source to be between turns. HTTP command receipts are not copied. Returns the new session.
     */
    public UUID branch(UUID sourceId, String name, String beforeTurn) throws Exception {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Enter a session name.");
        Session source = load(sourceId);
        AgentType type = AgentType.of(source);
        if (type.apiEventTable() == null)
            throw new IllegalArgumentException("Only Claude API and Qwen sessions can be branched.");
        if (source.effectiveArchived()) throw new IllegalStateException("Restore the session before branching it.");
        if (beforeTurn == null && "running".equals(source.state()))
            throw new IllegalStateException("Wait for the current turn to finish, or branch from one of your messages.");
        String sessions = schema + "." + type.sessionTable();
        String events = schema + "." + type.apiEventTable();
        UUID id = UUID.randomUUID();
        try (Connection connection = database.openConnection()) {
            connection.setAutoCommit(false);
            try {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET LOCAL lock_timeout = '5s'");
                    statement.execute("LOCK TABLE " + schema + ".project IN SHARE ROW EXCLUSIVE MODE");
                }
                long cut;
                ObjectNode draft = JSON.createObjectNode().put("text", "");
                draft.putArray("files");
                if (beforeTurn == null) {
                    try (PreparedStatement statement = connection.prepareStatement(
                            "SELECT next_event_number FROM " + sessions + " WHERE session_id = ? FOR SHARE")) {
                        statement.setQueryTimeout(15);
                        statement.setObject(1, sourceId);
                        try (ResultSet result = statement.executeQuery()) {
                            if (!result.next()) throw new IllegalArgumentException("Session contents are missing.");
                            cut = result.getLong(1);
                        }
                    }
                } else {
                    try (PreparedStatement statement = connection.prepareStatement("SELECT sequence, payload->'params' FROM "
                            + events + " WHERE session_id = ? AND payload->>'method' = 'ucai/submission'"
                            + " AND payload->'params'->>'id' = ?")) {
                        statement.setQueryTimeout(15);
                        statement.setObject(1, sourceId);
                        statement.setString(2, beforeTurn);
                        try (ResultSet result = statement.executeQuery()) {
                            if (!result.next()) throw new IllegalArgumentException("That message is not a saved submission of this session.");
                            cut = result.getLong(1);
                            JsonNode params = JSON.readTree(result.getString(2));
                            draft.put("text", params.path("text").asText(""));
                            for (JsonNode file : params.path("files")) draft.withArray("files").add(file.asText());
                        }
                    }
                }
                insert(connection, schema, id, source.projectId(), name, source.ai(), source.agentType(), source.workingDirectory());
                try (PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                        + ".session SET parent_session_id = ?, branch_sequence = ? WHERE id = ?")) {
                    statement.setQueryTimeout(15);
                    statement.setObject(1, sourceId);
                    statement.setLong(2, cut);
                    statement.setObject(3, id);
                    statement.executeUpdate();
                }
                try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + sessions
                        + " (session_id, config, draft, next_event_number) SELECT ?, config, ?::jsonb, ? FROM "
                        + sessions + " WHERE session_id = ?")) {
                    statement.setQueryTimeout(15);
                    statement.setObject(1, id);
                    statement.setString(2, draft.toString());
                    statement.setLong(3, cut);
                    statement.setObject(4, sourceId);
                    if (statement.executeUpdate() != 1) throw new IllegalArgumentException("Session contents are missing.");
                }
                // Event numbers are kept, so the branch's raw view matches its parent up to the cut.
                int copied;
                try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + events
                        + " (session_id, sequence, created_at, direction, payload) SELECT ?, sequence, created_at, direction, payload FROM "
                        + events + " WHERE session_id = ? AND sequence < ?")) {
                    statement.setQueryTimeout(60);
                    statement.setObject(1, id);
                    statement.setObject(2, sourceId);
                    statement.setLong(3, cut);
                    copied = statement.executeUpdate();
                }
                connection.commit();
                log.debug("Branched UCAI session {} into {} before event {}, {} events copied", sourceId, id, cut, copied);
                return id;
            } catch (Exception error) {
                connection.rollback();
                throw error;
            }
        }
    }

    private void change(UUID id, long revision, String column, Object value) throws Exception {
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + schema
                     + ".session SET " + column + " = ?, revision = revision + 1, updated_at = now() WHERE id = ? AND revision = ?")) {
            statement.setQueryTimeout(15);
            statement.setObject(1, value);
            statement.setObject(2, id);
            statement.setLong(3, revision);
            if (statement.executeUpdate() != 1) throw new IllegalStateException("Session changed. Refresh before saving.");
        }
    }

    /** Connection-lifetime lock: only one UCAI process may drive a particular agent session. */
    public Connection acquire(UUID id) throws Exception {
        Connection connection = database.openConnection();
        try {
            tryLock(connection, id, "This session is open for input in another UCAI window or API process.");
            try (PreparedStatement exists = connection.prepareStatement("SELECT 1 FROM " + schema + ".session WHERE id = ?")) {
                exists.setQueryTimeout(10);
                exists.setObject(1, id);
                try (ResultSet result = exists.executeQuery()) {
                    if (!result.next()) throw new IllegalArgumentException("Session no longer exists.");
                }
            }
            return connection;
        } catch (Exception error) {
            connection.close();
            throw error;
        }
    }

    /** The same lock as acquire, held by a connection that may hold several. */
    private void lock(Connection connection, Session session) throws Exception {
        tryLock(connection, session.id(), "Session " + session.label() + " is open for input in another UCAI window or API process.");
    }

    private void tryLock(Connection connection, UUID id, String busy) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("SELECT pg_try_advisory_lock(?, ?)")) {
            statement.setQueryTimeout(10);
            statement.setInt(1, schema.hashCode());
            statement.setInt(2, id.hashCode());
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                if (!result.getBoolean(1)) throw new IllegalStateException(busy);
            }
        }
    }

    private static Session read(ResultSet result) throws Exception {
        return new Session(result.getObject("id", UUID.class), result.getObject("project_id", UUID.class),
                result.getInt("number"), result.getString("name"), result.getString("ai"), result.getString("agent_type"),
                result.getString("working_directory"), result.getString("state"), result.getBoolean("archived"),
                result.getBoolean("effective_archived"), result.getObject("parent_session_id", UUID.class),
                result.getLong("branch_sequence"), // 0 when not a branch
                result.getTimestamp("created_at").toInstant(), result.getTimestamp("updated_at").toInstant(),
                result.getLong("revision"));
    }
}
