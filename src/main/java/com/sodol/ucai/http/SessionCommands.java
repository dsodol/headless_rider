package com.sodol.ucai.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.project.ProjectStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import static com.sodol.ucai.http.ApiJson.*;

/** Durable HTTP command receipts. An interrupted/unknown command is never replayed. */
final class SessionCommands {
    private final ProjectStore projects;
    private final UUID instance = UUID.randomUUID();
    private final String table;
    private final String sessionTable;
    SessionCommands(ProjectStore projects) { this(projects, com.sodol.ucai.session.AgentType.CODEX); }
    SessionCommands(ProjectStore projects, com.sodol.ucai.session.AgentType type) {
        this.projects = projects;
        table = type.commandTable();
        sessionTable = type.sessionTable();
    }

    void initialize() throws Exception {
        try (Connection connection = projects.database().openConnection(); Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(20);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s.%s (
                        session_id uuid NOT NULL REFERENCES %s.%s(session_id) ON DELETE RESTRICT,
                        id uuid NOT NULL, owner uuid NOT NULL,
                        request jsonb NOT NULL,
                        status text NOT NULL CHECK (status IN ('accepted', 'running', 'succeeded', 'failed')),
                        result jsonb, error text,
                        created_at timestamptz NOT NULL DEFAULT now(),
                        updated_at timestamptz NOT NULL DEFAULT now(),
                        PRIMARY KEY (session_id, id)
                    )
                    """.formatted(projects.schema(), table, projects.schema(), sessionTable));
        }
    }

    boolean accept(UUID session, UUID id, JsonNode request) throws Exception {
        try (Connection connection = projects.database().openConnection();
             PreparedStatement statement = connection.prepareStatement("INSERT INTO " + projects.schema()
                     + "." + table + " (session_id, id, owner, request, status) VALUES (?, ?, ?, ?::jsonb, 'accepted')"
                     + " ON CONFLICT DO NOTHING")) {
            statement.setQueryTimeout(15);
            statement.setObject(1, session);
            statement.setObject(2, id);
            statement.setObject(3, instance);
            statement.setString(4, request.toString());
            if (statement.executeUpdate() == 1) return true;
        }
        if (!get(session, id).path("request").equals(request))
            throw new IllegalStateException("Command ID already belongs to a different request.");
        return false;
    }

    ObjectNode get(UUID session, UUID id) throws Exception {
        try (Connection connection = projects.database().openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + projects.schema()
                     + "." + table + " WHERE session_id = ? AND id = ?")) {
            statement.setQueryTimeout(15);
            statement.setObject(1, session);
            statement.setObject(2, id);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new UcaiHttpServer.ApiError(404, "Command does not exist.");
                String status = row.getString("status");
                ObjectNode result = object().put("id", id.toString()).put("sessionId", session.toString())
                        .put("status", status).put("createdAt", row.getTimestamp("created_at").toInstant().toString())
                        .put("updatedAt", row.getTimestamp("updated_at").toInstant().toString());
                if (("accepted".equals(status) || "running".equals(status))
                        && !instance.equals(row.getObject("owner", UUID.class)))
                    result.put("status", "unknown").put("error",
                            "Accepted by another server instance. Inspect session events; this command will not be replayed.");
                result.set("request", JSON.readTree(row.getString("request")));
                String value = row.getString("result");
                if (value != null) result.set("result", JSON.readTree(value));
                String error = row.getString("error");
                if (error != null) result.put("error", error);
                return result;
            }
        }
    }

    void update(UUID session, UUID id, String status, JsonNode result, String error) throws Exception {
        try (Connection connection = projects.database().openConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE " + projects.schema()
                     + "." + table + " SET status = ?, result = ?::jsonb, error = ?, updated_at = now()"
                     + " WHERE session_id = ? AND id = ? AND owner = ?")) {
            statement.setQueryTimeout(15);
            statement.setString(1, status);
            statement.setString(2, result == null ? null : result.toString());
            statement.setString(3, error);
            statement.setObject(4, session);
            statement.setObject(5, id);
            statement.setObject(6, instance);
            if (statement.executeUpdate() != 1) throw new IllegalStateException("Command ownership changed.");
        }
    }
}
