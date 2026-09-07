package com.sodol.japp.subapps.codex_ui;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.dscw.mcp.tools.McpTool;
import com.sodol.dscw.mcp.tools.ToolResult;
import com.sodol.dscw.mcp.tools.ToolSchema;

import java.util.function.Consumer;

/**
 * The one channel a Codex "participant" observer uses to speak. Codex watches a Claude Code
 * conversation silently (its standing instructions forbid unsolicited replies) and, when asked,
 * calls this tool exactly once with its opinion. The tool never touches files or the Claude
 * session; it just hands the text to a sink the {@link CodexParticipant} supplied, which surfaces
 * it in the "Codex participant" tab.
 *
 * <p>Read-only by contract: it mutates nothing. That is why it can live on an observer context
 * that otherwise exposes only read tools.</p>
 */
public class ProvideOpinionTool extends McpTool {

    private static final ObjectMapper JSON = new ObjectMapper();

    @JsonProperty(required = true)
    @JsonPropertyDescription("Your opinion on the Claude Code conversation, in full prose.")
    private String opinion;

    @JsonPropertyDescription("Optional one-line headline summarising the opinion.")
    private String summary;

    private final Consumer<Opinion> sink;

    /** @param sink receives the delivered opinion on the MCP request thread; may be null. */
    public ProvideOpinionTool(Consumer<Opinion> sink) {
        super(null);
        this.sink = sink;
    }

    public static ToolSchema schema() {
        ObjectNode props = JSON.createObjectNode();

        ObjectNode opinionProp = props.putObject("opinion");
        opinionProp.put("type", "string");
        opinionProp.put("description", "Your opinion on the Claude Code conversation, in full prose.");

        ObjectNode summaryProp = props.putObject("summary");
        summaryProp.put("type", "string");
        summaryProp.put("description", "Optional one-line headline summarising the opinion.");

        ObjectNode inputSchema = JSON.createObjectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", props);
        inputSchema.putArray("required").add("opinion");

        return new ToolSchema(
                "provide_opinion",
                "Provide your opinion on the Claude Code conversation you are observing. "
                        + "Use this ONLY when explicitly asked for an opinion. Call it exactly once "
                        + "per request, with your full view in `opinion`.",
                inputSchema,
                ToolSchema.Hints.READ_ONLY);
    }

    @Override
    public String getToolName() {
        return "provide_opinion";
    }

    @Override
    public ToolResult run() {
        // Never let a sink failure turn into an MCP error the model must reason about.
        try {
            if (sink != null) {
                sink.accept(new Opinion(
                        opinion == null ? "" : opinion,
                        summary == null ? "" : summary));
            }
        } catch (RuntimeException e) {
            // swallow: delivery is best-effort; the model has done its part.
        }
        return ToolResult.success("Opinion received. Thank you.");
    }

    /** A delivered opinion: full prose plus an optional one-line headline. */
    public record Opinion(String text, String summary) {}
}
