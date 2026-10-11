package com.sodol.ucai.session;

import com.fasterxml.jackson.databind.JsonNode;

/** View of either agent's saved state, without mixing their native data or event tables. */
public interface SessionData {
    Session session();
    SessionConfig config();
    String nativeId();
    JsonNode draft();
    long revision();
    SessionData withSession(Session session);
}
