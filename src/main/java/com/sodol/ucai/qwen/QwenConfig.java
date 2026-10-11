package com.sodol.ucai.qwen;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.session.SessionConfig;
import java.util.UUID;

/**
 * Qwen chat-completions settings. Qwen keeps no conversation state, so UCAI's saved
 * messages are the conversation; tools are UCAI's own HR tools run in process.
 */
public final class QwenConfig extends SessionConfig {
    public static final String DEFAULT_MODEL = "qwen3.8-max";
    /** null uses the application base URL. */
    public String baseUrl;
    public boolean enableThinking = true;
    /** 0 leaves the thinking budget to the model. */
    public int thinkingBudget;
    /** null leaves sampling temperature to the model. */
    public Double temperature;
    /** 0 leaves the output limit to the model. */
    public int maxTokens;
    /** Model/tool round trips allowed in one turn before UCAI stops the loop. */
    public int maxToolRounds = 50;
    public boolean parallelToolCalls = true;
    /** Model context window in tokens for the ctx percentage; 0 when unknown (the API does not report it). */
    public int contextWindow;

    public static QwenConfig from(ProjectCatalog catalog, UUID project) {
        QwenConfig config = new QwenConfig();
        config.applyDefaults(catalog, project);
        return config;
    }

    public String effectiveModel() { return model.isBlank() ? DEFAULT_MODEL : model; }

    @Override public void validate() {
        super.validate();
        // Qwen accepts reasoning_effort or thinking_budget, never both; sending both is an API error.
        if (!effort.isEmpty() && thinkingBudget > 0)
            throw new IllegalArgumentException("Qwen accepts a reasoning effort or a thinking budget, not both.");
        if (effort.isBlank() != effort.isEmpty())
            throw new IllegalArgumentException("Qwen effort is a level name or empty for the model default.");
        if (agentHome != null && !agentHome.isEmpty())
            throw new IllegalArgumentException("Qwen API sessions have no native agent home.");
        if (mcpPort != 0) throw new IllegalArgumentException("Qwen runs UCAI tools in process; the MCP port must be 0.");
        if (baseUrl != null && !baseUrl.isBlank() && !baseUrl.strip().startsWith("https://"))
            throw new IllegalArgumentException("Qwen base URL must use https://");
        if (thinkingBudget < 0) throw new IllegalArgumentException("Thinking budget must be 0 (model default) or positive.");
        if (maxTokens < 0) throw new IllegalArgumentException("Max tokens must be 0 (model default) or positive.");
        if (temperature != null && (temperature < 0 || temperature > 2))
            throw new IllegalArgumentException("Temperature must be from 0 to 2.");
        if (contextWindow < 0) throw new IllegalArgumentException("Context window must be 0 (unknown) or positive.");
        if (maxToolRounds < 1 || maxToolRounds > 500) throw new IllegalArgumentException("Max tool rounds must be from 1 to 500.");
    }

    /** One system message: the selected prompt (unless None), project instructions and the tool context. */
    public String systemMessage(String workingDirectory) {
        StringBuilder text = new StringBuilder();
        if (!"none".equals(systemPromptMode) && !systemPrompt.isEmpty()) text.append(systemPrompt);
        if (!instructions.isEmpty()) text.append(text.isEmpty() ? "" : "\n\n").append(instructions);
        if (mcpEnabled) {
            text.append(text.isEmpty() ? "" : "\n\n").append("Working directory: ").append(workingDirectory);
            if (!mcpDirectories.isEmpty()) text.append("\nAdditional directories: ").append(String.join(", ", mcpDirectories));
            text.append("\nUse the provided tools to inspect").append(developmentTools ? " and change" : "")
                    .append(" files; pass absolute paths.");
        }
        return text.toString();
    }

    /** Request parameters other than messages and tools. */
    public ObjectNode requestOptions() {
        ObjectNode body = JsonNodeFactory.instance.objectNode().put("model", effectiveModel()).put("stream", true);
        body.putObject("stream_options").put("include_usage", true);
        body.put("enable_thinking", enableThinking);
        // reasoning_effort and thinking_budget are mutually exclusive; effort wins when both are held.
        if (enableThinking && !effort.isEmpty()) body.put("reasoning_effort", effort);
        else if (enableThinking && thinkingBudget > 0) body.put("thinking_budget", thinkingBudget);
        if (temperature != null) body.put("temperature", temperature);
        if (maxTokens > 0) body.put("max_tokens", maxTokens);
        return body;
    }

    public void addTools(ObjectNode body, ArrayNode tools) {
        if (tools == null || tools.isEmpty()) return;
        body.set("tools", tools);
        body.put("parallel_tool_calls", parallelToolCalls);
    }
}
