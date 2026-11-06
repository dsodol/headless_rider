package com.sodol.ucai.session;

import java.time.Instant;
import java.util.UUID;

/**
 * Agent-independent identity and lifecycle. Conversation contents belong to the agent's tables.
 * archived is this session's own flag; effectiveArchived also counts an archived parent session,
 * so archiving a session archives its branches. parentId is the session a branch was made from
 * (null otherwise) and branchSequence the first of the parent's events it did not copy (0 otherwise).
 */
public record Session(UUID id, UUID projectId, int number, String name, String ai, String agentType,
                      String workingDirectory, String state, boolean archived, boolean effectiveArchived,
                      UUID parentId, long branchSequence,
                      Instant createdAt, Instant updatedAt, long revision) {
    public String label() { return "#" + number + " " + name; }
}
