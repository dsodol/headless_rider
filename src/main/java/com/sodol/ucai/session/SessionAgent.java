package com.sodol.ucai.session;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** Operations shared by the Codex and Claude Code runtimes. Callbacks run off SWT. */
public interface SessionAgent {
    /**
     * How the status text starts, with active false, when a turn finished normally and the agent
     * waits for input. The chat's auto continue sends its review message on this text.
     */
    String TURN_COMPLETED = "Turn completed";

    interface Listener {
        void loaded(SessionData data, boolean writable);
        void status(String text, boolean active);
        void request(JsonNode request);
        void resolved(JsonNode requestId);
        void sent(String submissionId);
        void failure(String message);
        /** Desktop hosts add the same editor/integration tools as HR; HTTP hosts need no SWT. */
        default void registerMcpTools(com.sodol.dscw.mcp.generic.McpContext context,
                                      com.sodol.infra.SandboxRegistryRealPaths registry,
                                      boolean developmentTools) { }
    }
    boolean isClosed();
    boolean isActive();
    boolean hasPendingRequest(JsonNode id);
    CompletableFuture<Void> open();
    CompletableFuture<Void> connect();
    CompletableFuture<Void> sendAsync(String submissionId, String text, List<Path> files);
    default CompletableFuture<Void> pushChannel(String text) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("This agent has no Claude channel."));
    }
    CompletableFuture<Void> interrupt();
    CompletableFuture<Void> answer(JsonNode id, JsonNode response);
    CompletableFuture<Void> saveDraft(JsonNode draft, Consumer<Boolean> done);
    CompletableFuture<Void> saveConfig(SessionConfig config, long revision);
    /**
     * Model and reasoning effort for the live conversation. Unlike {@link #saveConfig} this never
     * stops the native process; each agent applies as much as its runtime allows and reports the
     * rest as pending. Empty values select the agent's own default.
     */
    CompletableFuture<Void> setModel(String model, String effort);
    CompletableFuture<Void> models(Consumer<JsonNode> result);
    void close(JsonNode draft, Consumer<Boolean> done);
}
