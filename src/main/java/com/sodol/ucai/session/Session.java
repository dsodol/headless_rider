package com.sodol.ucai.session;

import java.time.Instant;
import java.util.UUID;

/** Agent-independent identity and lifecycle. Conversation contents belong to the agent's tables. */
public record Session(UUID id, UUID projectId, int number, String name, String ai, String agentType,
                      String workingDirectory, String state, boolean archived,
                      Instant createdAt, Instant updatedAt, long revision) {
    public String label() { return "#" + number + " " + name; }
}
