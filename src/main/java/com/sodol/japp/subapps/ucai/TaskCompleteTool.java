package com.sodol.japp.subapps.ucai;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.dscw.mcp.tools.McpTool;
import com.sodol.dscw.mcp.tools.ToolResult;
import com.sodol.dscw.mcp.tools.ToolSchema;

import java.util.function.Supplier;

/**
 * The agent calls this when the auto continue message asks it to and the task is done. The chat
 * that registered it switches its own auto continue off; the reply says what happened.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class TaskCompleteTool extends McpTool {
    public static final String NAME = "task_complete";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Supplier<String> stopAutoContinue;

    /** stopAutoContinue runs on the MCP thread and returns the text the agent receives. */
    public TaskCompleteTool(Supplier<String> stopAutoContinue) {
        super(null);
        this.stopAutoContinue = stopAutoContinue;
    }

    public static ToolSchema schema() {
        ObjectNode inputSchema = JSON.createObjectNode();
        inputSchema.put("type", "object");
        inputSchema.putObject("properties");
        return new ToolSchema(NAME,
                "Call this only when a message asks you to call task_complete, and only after you have verified "
                        + "that the task is complete in full. It switches off auto continue for this chat, so no "
                        + "further review messages are sent. Takes no arguments.",
                inputSchema);
    }

    @Override public String getToolName() { return NAME; }

    @Override public ToolResult run() {
        return ToolResult.success(stopAutoContinue.get());
    }
}
