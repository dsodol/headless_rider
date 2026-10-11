package com.sodol.ucai.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.subapps.codex_ui.CodexAppServerClient;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Reads native Codex history through the shared HR client. Never starts or resumes a thread. */
public final class CodexHistory implements AutoCloseable {
    private final CodexAppServerClient client = new CodexAppServerClient("ucai-codex-history", null, null);

    public CodexHistory(Path directory) throws Exception { this(directory, null); }

    /** Explicit executable tokens are reserved for local protocol checks. */
    public CodexHistory(Path directory, List<String> commandOverride) throws Exception {
        this(directory, commandOverride, java.util.Map.of());
    }

    public CodexHistory(Path directory, List<String> commandOverride, java.util.Map<String, String> environment) throws Exception {
        try {
            List<String> command = commandOverride == null
                    ? List.of("cmd.exe", "/d", "/c", "codex", "app-server") : List.copyOf(commandOverride);
            if (!client.start(command, directory, environment))
                throw new Unavailable("Could not start Codex. Install the Codex CLI and sign in with codex login.", null);
            ObjectNode params = CodexAppServerClient.obj();
            params.putObject("clientInfo").put("name", "ucai-history").put("title", "UCAI session import").put("version", "1.0");
            params.putObject("capabilities").put("experimentalApi", true);
            request("initialize", params);
            if (!client.notify("initialized", CodexAppServerClient.obj()))
                throw new IllegalStateException("Codex history initialization failed.");
        } catch (Exception error) {
            client.close();
            throw error;
        }
    }

    public ObjectNode list(String cursor, int limit, String search, boolean archived, boolean includeSubagents) throws Exception {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("History page size must be between 1 and 100.");
        ObjectNode params = CodexAppServerClient.obj().put("limit", limit).put("sortKey", "updated_at").put("archived", archived);
        params.putArray("modelProviders"); // Include every configured provider.
        var sources = params.putArray("sourceKinds");
        for (String source : List.of("cli", "vscode", "exec", "appServer", "unknown")) sources.add(source);
        if (includeSubagents) for (String source : List.of("subAgent", "subAgentReview", "subAgentCompact",
                "subAgentThreadSpawn", "subAgentOther")) sources.add(source);
        if (cursor != null && !cursor.isBlank()) params.put("cursor", cursor);
        if (search != null && !search.isBlank()) params.put("searchTerm", search.trim());
        JsonNode result = request("thread/list", params);
        if (!result.isObject() || !result.path("data").isArray())
            throw new IllegalStateException("Codex returned an invalid history page.");
        return (ObjectNode) result.deepCopy();
    }

    public ObjectNode read(String threadId) throws Exception {
        validateId(threadId);
        JsonNode thread = request("thread/read", CodexAppServerClient.obj()
                .put("threadId", threadId).put("includeTurns", true)).path("thread");
        if (!thread.isObject() || !threadId.equals(thread.path("id").asText()) || !thread.path("turns").isArray())
            throw new IllegalStateException("Codex did not return the complete requested thread.");
        validateThread(thread);
        return (ObjectNode) thread.deepCopy();
    }

    public static void validateThread(JsonNode thread) {
        if (thread == null || !thread.isObject() || !thread.path("id").isTextual() || !thread.path("turns").isArray())
            throw new IllegalArgumentException("A complete saved Codex thread is required.");
        validateId(thread.path("id").textValue());
        if (thread.path("ephemeral").asBoolean()) throw new IllegalArgumentException("Only saved Codex threads can be imported.");
        for (JsonNode turn : thread.path("turns")) {
            if (!turn.isObject() || !turn.path("id").isTextual() || !turn.path("items").isArray()
                    || turn.hasNonNull("itemsView") && !"full".equals(turn.path("itemsView").asText()))
                throw new IllegalStateException("Codex returned incomplete turn history. Update Codex and retry the import.");
        }
    }

    public static final class Unavailable extends Exception {
        public Unavailable(String message, Throwable cause) { super(message, cause); }
    }

    private JsonNode request(String method, ObjectNode params) throws Exception {
        try { return client.request(method, params, 60000).get(61, TimeUnit.SECONDS); }
        catch (java.util.concurrent.ExecutionException error) {
            Throwable cause = error.getCause();
            throw new Unavailable("Codex " + method + " failed: " + cause.getMessage(), cause);
        } catch (java.util.concurrent.TimeoutException error) {
            throw new Unavailable("Codex " + method + " timed out. Retry when Codex is available.", error);
        }
    }

    public static void validateId(String id) {
        if (id == null || id.isBlank() || !id.equals(id.trim()) || id.length() > 256)
            throw new IllegalArgumentException("A native Codex thread ID is required.");
    }

    public static String title(JsonNode thread) {
        String text = thread.path("name").asText("").strip();
        if (text.isEmpty()) text = thread.path("preview").asText("").strip();
        if (text.isEmpty()) return "Codex " + thread.path("id").asText();
        int end = text.indexOf('\n');
        if (end >= 0) text = text.substring(0, end).strip();
        return text.length() > 160 ? text.substring(0, 160) : text;
    }

    @Override public void close() { client.close(); }
}
