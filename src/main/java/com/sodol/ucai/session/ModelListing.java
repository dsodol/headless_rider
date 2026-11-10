package com.sodol.ucai.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.sodol.japp.subapps.codex_ui.CodexAppServerClient;
import com.sodol.japp.subapps.headless_rider.ClaudeCodeClient;
import com.sodol.japp.subapps.headless_rider.ClaudeCodeOptions;
import com.sodol.ucai.anthropic.AnthropicClient;
import com.sodol.ucai.anthropic.AnthropicConfig;
import com.sodol.ucai.anthropic.AnthropicSettings;
import com.sodol.ucai.claude.ClaudeConfig;
import com.sodol.ucai.codex.CodexAgent;
import com.sodol.ucai.codex.CodexConfig;
import com.sodol.ucai.qwen.QwenClient;
import com.sodol.ucai.qwen.QwenConfig;
import com.sodol.ucai.qwen.QwenSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Reads an agent's own model list without a session, for the New Session dialog. A CLI agent is
 * started just long enough to answer and then stopped; an API agent takes one request. The result
 * has the shape {@link SessionAgent#models} delivers, so {@link AgentModels#parse} and the saved
 * catalogue treat both alike. Blocks for up to about a minute; call it off the UI thread.
 */
public final class ModelListing {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private ModelListing() { }

    /**
     * @param config    the dialog's settings for this agent: home, base URL and native options apply
     * @param directory working directory for a CLI agent, or null to inherit the application's
     */
    public static JsonNode read(AgentType type, SessionConfig config, Path directory, AgentHomes homes,
                                QwenSettings qwen, AnthropicSettings anthropic) throws Exception {
        log.debug("Reading the {} model list without a session, directory={}", type.label, directory);
        return switch (type) {
            case CODEX, CODEX_TERMINAL -> codex(type, config, directory, homes);
            case CLAUDE -> claude((ClaudeConfig) config, directory, homes);
            case ANTHROPIC -> {
                AnthropicConfig api = (AnthropicConfig) config;
                yield new AnthropicClient(anthropic.effectiveBaseUrl(api.baseUrl), anthropic.apiKey(), api.betaHeaders)
                        .get("/v1/models?limit=1000");
            }
            case QWEN -> {
                QwenConfig api = (QwenConfig) config;
                yield new QwenClient(qwen.effectiveBaseUrl(api.baseUrl), qwen.apiKey()).get("/models");
            }
        };
    }

    /** Both Codex agents run the same CLI on the same home, so the terminal agent's list comes from the app-server too. */
    private static JsonNode codex(AgentType type, SessionConfig config, Path directory, AgentHomes homes) throws Exception {
        final CodexAppServerClient client = new CodexAppServerClient("ucai-model-list", notification -> { }, null);
        try {
            CodexConfig launch = config instanceof CodexConfig codex ? codex : new CodexConfig();
            if (!client.start(CodexAgent.launchCommand(launch, null), directory, homes.environment(type, config.agentHome)))
                throw new IllegalStateException("Could not start Codex. Install the Codex CLI and sign in with codex login.");
            await(client.request("initialize", CodexAgent.initializeParams(), 20000), 21000);
            if (!client.notify("initialized", CodexAppServerClient.obj())) throw new IllegalStateException("Codex initialization failed.");
            return CodexAgent.listModels((method, params, timeout) -> await(client.request(method, params, timeout), timeout + 1000));
        } finally {
            client.close();
        }
    }

    /**
     * The session's native options apply, since their environment or arguments can change what the
     * CLI lists. No MCP servers start and nothing is saved as a conversation.
     */
    private static JsonNode claude(ClaudeConfig config, Path directory, AgentHomes homes) throws Exception {
        ClaudeCodeOptions options = new ClaudeCodeOptions();
        config.nativeOptions.apply(options);
        options.directory(directory).persistSession(false).strictMcpConfig(true).mcpServers(ClaudeCodeClient.object());
        for (var entry : homes.environment(AgentType.CLAUDE, config.agentHome).entrySet())
            options.environment(entry.getKey(), entry.getValue());
        try (ClaudeCodeClient client = new ClaudeCodeClient(options, new ClaudeCodeClient.Listener() {
            @Override public void onStderr(String line) { log.debug("Claude model list stderr: {}", line); }
        })) {
            await(client.start(), 65000);
            return await(client.listModels(), 30000);
        }
    }

    /** The future's own failure, not the ExecutionException around it, so the dialog shows its message. */
    private static JsonNode await(CompletableFuture<JsonNode> future, long timeoutMs) throws Exception {
        try { return future.get(timeoutMs, TimeUnit.MILLISECONDS); }
        catch (ExecutionException error) {
            if (error.getCause() instanceof Exception cause) throw cause;
            throw error;
        }
    }
}
