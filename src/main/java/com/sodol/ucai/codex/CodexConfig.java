package com.sodol.ucai.codex;

import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.session.SessionConfig;
import java.util.List;
import java.util.UUID;

/** Codex settings and the creation-time snapshot of project defaults. */
public final class CodexConfig extends SessionConfig {
    // Match HR Codex UI: file changes go through MCP unless native writes are explicitly enabled.
    public String sandbox = "read-only";
    public String approvalPolicy = "on-request";
    public String webSearch = "";

    /** Thread-scoped overrides; also apply on resume without editing the user's Codex config. */
    public com.fasterxml.jackson.databind.node.ObjectNode nativeOverrides() {
        var config = com.sodol.japp.subapps.codex_ui.CodexAppServerClient.obj();
        if (!effort.isEmpty()) config.put("model_reasoning_effort", effort);
        if (disableShellTools) {
            config.put("features.shell_tool", false);
            config.put("features.unified_exec", false);
        }
        if (!webSearch.isEmpty()) config.put("web_search", webSearch);
        return config;
    }

    public static CodexConfig from(ProjectCatalog catalog, UUID projectId) {
        CodexConfig config = new CodexConfig();
        config.applyDefaults(catalog, projectId);
        return config;
    }

    @Override public void validate() {
        super.validate();
        if (sandbox == null || approvalPolicy == null || webSearch == null)
            throw new IllegalArgumentException("Codex settings use empty values, not null.");
        if (!List.of("", "disabled", "cached", "live").contains(webSearch))
            throw new IllegalArgumentException("Unsupported Codex web search mode.");
        if (!List.of("read-only", "workspace-write", "danger-full-access").contains(sandbox))
            throw new IllegalArgumentException("Unsupported Codex sandbox.");
        if (!List.of("on-request", "untrusted", "never").contains(approvalPolicy))
            throw new IllegalArgumentException("Unsupported Codex approval policy.");
        // Codex efforts are per-model and new levels ship over time; model/list decides what is
        // offered, and the model itself rejects a pair it does not accept.
        if (effort.isBlank() != effort.isEmpty())
            throw new IllegalArgumentException("Reasoning effort is a level name or empty for the model default.");
    }
}
