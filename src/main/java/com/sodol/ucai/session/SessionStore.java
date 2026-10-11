package com.sodol.ucai.session;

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

/** Common session metadata. Does not own messages, tools or native agent state. */
public final class SessionStore {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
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

    public List<Session> list() throws Exception {
        List<Session> sessions = new ArrayList<>();
        try (Connection connection = database.openConnection();
             Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(15);
            try (ResultSet result = statement.executeQuery("SELECT * FROM " + schema
                    + ".session ORDER BY project_id, number")) {
                while (result.next()) sessions.add(read(result));
            }
        }
        return List.copyOf(sessions);
    }

    public Session load(UUID id) throws Exception {
        try (Connection connection = database.openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + schema + ".session WHERE id = ?")) {
            statement.setQueryTimeout(15);
            statement.setObject(1, id);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("Session no longer exists.");
                return read(result);
            }
        }
    }

    public void rename(UUID id, long revision, String name) throws Exception {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Enter a session name.");
        change(id, revision, "name", name.trim());
    }

    public void archive(UUID id, long revision, boolean archived) throws Exception {
        try (Connection lease = acquire(id)) {
            change(id, revision, "archived", archived);
        }
    }

    /** Deletes one UCAI session atomically while excluding every native input owner. */
    public void delete(UUID id, long revision) throws Exception {
        try (Connection connection = acquire(id)) {
            connection.setAutoCommit(false);
            try {
                Session current;
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT * FROM " + schema + ".session WHERE id = ? FOR UPDATE")) {
                    statement.setQueryTimeout(15);
                    statement.setObject(1, id);
                    try (ResultSet result = statement.executeQuery()) {
                        if (!result.next()) throw new IllegalArgumentException("Session no longer exists.");
                        current = read(result);
                    }
                }
                if (current.revision() != revision)
                    throw new IllegalStateException("Session changed. Refresh before deleting.");
                AgentType.of(current).deleteContents(connection, schema, id);
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM " + schema + ".session WHERE id = ? AND revision = ?")) {
                    statement.setQueryTimeout(15);
                    statement.setObject(1, id);
                    statement.setLong(2, revision);
                    if (statement.executeUpdate() != 1)
                        throw new IllegalStateException("Session changed. Refresh before deleting.");
                }
                connection.commit();
                log.debug("Deleted UCAI session {}, agent={}, project={}", id, current.agentType(), current.projectId());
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
        try (PreparedStatement statement = connection.prepareStatement("SELECT pg_try_advisory_lock(?, ?)")) {
            statement.setQueryTimeout(10);
            statement.setInt(1, schema.hashCode());
            statement.setInt(2, id.hashCode());
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                if (!result.getBoolean(1)) throw new IllegalStateException("This session is open for input in another UCAI window or API process.");
            }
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

    private static Session read(ResultSet result) throws Exception {
        return new Session(result.getObject("id", UUID.class), result.getObject("project_id", UUID.class),
                result.getInt("number"), result.getString("name"), result.getString("ai"), result.getString("agent_type"),
                result.getString("working_directory"), result.getString("state"), result.getBoolean("archived"),
                result.getTimestamp("created_at").toInstant(), result.getTimestamp("updated_at").toInstant(),
                result.getLong("revision"));
    }
}
