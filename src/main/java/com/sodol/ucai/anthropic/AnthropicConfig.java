package com.sodol.ucai.anthropic;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.session.SessionConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Anthropic Messages API settings. The API keeps no conversation state, so UCAI's saved
 * messages are the conversation; tools are UCAI's own HR tools run in process.
 */
public final class AnthropicConfig extends SessionConfig {
    public static final String DEFAULT_MODEL = "claude-fable-5-1";
    /**
     * default sends no thinking type, which the current models treat as adaptive; adaptive and
     * disabled name the request value; enabled is the older fixed budget that models from 4.7 on reject.
     */
    public static final List<String> THINKING_MODES = List.of("default", "adaptive", "disabled", "enabled");
    /** default leaves the API's choice, which hides thinking text on the current models. */
    public static final List<String> THINKING_DISPLAYS = List.of("default", "summarized", "omitted");
    /** null uses the application base URL. */
    public String baseUrl;
    public String thinkingMode = "default";
    /** Summarized by default so the transcript shows reasoning, as it does for the other agents. */
    public String thinkingDisplay = "summarized";
    /** Sent for maxTokens 0 when the model's own maximum cannot be looked up; the API requires a number. */
    public static final int FALLBACK_MAX_TOKENS = 32000;
    /** Used only with the enabled mode; the API requires at least 1024 and less than maxTokens. */
    public int thinkingBudget = 8192;
    /** null leaves sampling temperature to the model. */
    public Double temperature;
    /**
     * The hard limit on thinking plus reply text in one response. 0 sends the model's own maximum,
     * which the agent looks up from the API, so the limit follows a change of model.
     */
    public int maxTokens;
    /** Model/tool round trips allowed in one turn before UCAI stops the loop. */
    public int maxToolRounds = 50;
    public boolean parallelToolCalls = true;
    /** Marks the system prompt and the latest message as cache breakpoints, so a tool loop reuses its prefix. */
    public boolean promptCaching = true;
    /** Model context window in tokens for the ctx percentage; 0 when unknown. The model list reports it. */
    public int contextWindow;
    /** Values for the anthropic-beta header, one feature name each; empty sends no header. */
    public List<String> betaHeaders = new ArrayList<>();

    public static AnthropicConfig from(ProjectCatalog catalog, UUID project) {
        AnthropicConfig config = new AnthropicConfig();
        config.applyDefaults(catalog, project);
        return config;
    }

    public String effectiveModel() { return model.isBlank() ? DEFAULT_MODEL : model; }

    @Override public void validate() {
        super.validate();
        if (effort.isBlank() != effort.isEmpty())
            throw new IllegalArgumentException("Effort is a level name or empty for the model default.");
        if (agentHome != null && !agentHome.isEmpty())
            throw new IllegalArgumentException("Anthropic API sessions have no native agent home.");
        if (mcpPort != 0) throw new IllegalArgumentException("The Anthropic API agent runs UCAI tools in process; the MCP port must be 0.");
        if (baseUrl != null && !baseUrl.isBlank() && !baseUrl.strip().startsWith("https://"))
            throw new IllegalArgumentException("Anthropic base URL must use https://");
        if (thinkingMode == null || !THINKING_MODES.contains(thinkingMode))
            throw new IllegalArgumentException("Thinking mode must be default, adaptive, disabled or enabled.");
        if (thinkingDisplay == null || !THINKING_DISPLAYS.contains(thinkingDisplay))
            throw new IllegalArgumentException("Thinking display must be default, summarized or omitted.");
        if (maxTokens < 0) throw new IllegalArgumentException("Max output tokens must be 0 (model maximum) or positive.");
        if ("enabled".equals(thinkingMode)) {
            if (thinkingBudget < 1024) throw new IllegalArgumentException("Thinking budget must be at least 1024 tokens.");
            // With 0 the limit is only known when sending; the API checks the budget against it then.
            if (maxTokens > 0 && thinkingBudget >= maxTokens) throw new IllegalArgumentException("Thinking budget must be less than max output tokens.");
        } else if (thinkingBudget < 0) throw new IllegalArgumentException("Thinking budget must be 0 or positive.");
        if ("disabled".equals(thinkingMode) && !"default".equals(thinkingDisplay))
            throw new IllegalArgumentException("Thinking display has no meaning when thinking is disabled; choose default.");
        if (temperature != null && (temperature < 0 || temperature > 1))
            throw new IllegalArgumentException("Temperature must be from 0 to 1.");
        if (contextWindow < 0) throw new IllegalArgumentException("Context window must be 0 (unknown) or positive.");
        if (maxToolRounds < 1 || maxToolRounds > 500) throw new IllegalArgumentException("Max tool rounds must be from 1 to 500.");
        if (betaHeaders == null) throw new IllegalArgumentException("Beta headers use an empty list, not null.");
        for (String beta : betaHeaders)
            if (beta == null || beta.isBlank() || !beta.matches("[A-Za-z0-9._-]+"))
                throw new IllegalArgumentException("Beta header values are single feature names such as context-1m-2025-08-07.");
    }

    /** One system prompt: the selected prompt (unless None) and project instructions, nothing generated. */
    public String systemMessage() {
        StringBuilder text = new StringBuilder();
        if (!"none".equals(systemPromptMode) && !systemPrompt.isEmpty()) text.append(systemPrompt);
        if (!instructions.isEmpty()) text.append(text.isEmpty() ? "" : "\n\n").append(instructions);
        return text.toString();
    }

    /**
     * Request parameters other than system, messages and tools.
     * @param outputLimit the max_tokens to send: maxTokens when set, else the model maximum the agent looked up
     */
    public ObjectNode requestOptions(int outputLimit) {
        ObjectNode body = JsonNodeFactory.instance.objectNode().put("model", effectiveModel())
                .put("max_tokens", outputLimit).put("stream", true);
        ObjectNode thinking = thinkingOptions();
        if (thinking != null) body.set("thinking", thinking);
        if (!effort.isEmpty()) body.putObject("output_config").put("effort", effort);
        if (temperature != null) body.put("temperature", temperature);
        return body;
    }

    /**
     * The thinking object, or null to leave the model's own default. A display choice alone
     * still needs a type, and adaptive is the one every current model accepts.
     */
    public ObjectNode thinkingOptions() {
        boolean display = !"default".equals(thinkingDisplay);
        ObjectNode thinking = JsonNodeFactory.instance.objectNode();
        switch (thinkingMode) {
            case "disabled" -> { return thinking.put("type", "disabled"); }
            case "enabled" -> thinking.put("type", "enabled").put("budget_tokens", thinkingBudget);
            case "adaptive" -> thinking.put("type", "adaptive");
            default -> {
                if (!display) return null;
                thinking.put("type", "adaptive");
            }
        }
        if (display) thinking.put("display", thinkingDisplay);
        return thinking;
    }

    public void addTools(ObjectNode body, ArrayNode tools) {
        if (tools == null || tools.isEmpty()) return;
        body.set("tools", tools);
        body.putObject("tool_choice").put("type", "auto").put("disable_parallel_tool_use", !parallelToolCalls);
    }
}
