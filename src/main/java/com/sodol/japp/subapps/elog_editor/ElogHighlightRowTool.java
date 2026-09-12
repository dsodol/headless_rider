package com.sodol.japp.subapps.elog_editor;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.dscw.mcp.generic.McpContext;
import com.sodol.dscw.mcp.tools.McpTool;
import com.sodol.dscw.mcp.tools.ToolResult;
import com.sodol.dscw.mcp.tools.ToolSchema;
import com.sodol.infra.SandboxRegistry;
import com.sodol.japp.core.App;
import org.eclipse.swt.widgets.Display;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Path;

/** Applies a row marker using the session identity supplied by the server, never by tool arguments. */
public final class ElogHighlightRowTool extends McpTool {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Binding(SandboxRegistry registry, App app, String sessionId) {
        McpTool createTool() { return new ElogHighlightRowTool(this); }
        McpTool createListTool() { return new ElogListEditorsTool(registry, app, sessionId); }
    }

    @JsonIgnore private final Binding binding;
    @JsonProperty private String path;
    @JsonProperty private JsonNode row;
    @JsonProperty private JsonNode reveal;
    private Path resolvedPath;
    private Integer requestedRow;
    private boolean shouldReveal;
    private ToolResult result;

    private ElogHighlightRowTool(Binding binding) {
        super(null);
        this.binding = binding;
    }

    public static void register(McpContext context, SandboxRegistry registry, App app, String sessionId) {
        Binding binding = new Binding(registry, app, sessionId);
        context.addTool(binding::createTool, schema());
        context.addTool(binding::createListTool, ElogListEditorsTool.schema());
    }

    public static ToolSchema schema() {
        ObjectNode input = JSON.createObjectNode();
        input.put("type", "object");
        input.put("additionalProperties", false);
        ObjectNode props = input.putObject("properties");
        props.putObject("path").put("type", "string")
                .put("description", "Path of a file already open in ElogEditor in this application.");
        ObjectNode row = props.putObject("row");
        row.putArray("type").add("integer").add("null");
        row.put("minimum", 1);
        row.put("description", "1-based row to highlight; null clears the current highlight.");
        props.putObject("reveal").put("type", "boolean").put("default", true)
                .put("description", "Show the editor and scroll the row into view, preserving caret and selection.");
        input.putArray("required").add("path").add("row");
        return new ToolSchema("guided_reading_highlight_row",
                "Highlight one full row in an open ElogEditor file. Requires MCP mode and this chat selected "
                + "as the collaboration session. Use guided_reading_list_editors to discover eligible files. "
                + "Reloads external changes before resolving the row. Returns rowText from the highlighted "
                + "editor row, preserving whitespace without its line ending; rowText is null when clearing. "
                + "A new highlight replaces the old one; text changes clear it. Does not change file content.",
                input, new ToolSchema.Hints(false, false, true, false));
    }

    @Override
    public String getToolName() { return "guided_reading_highlight_row"; }

    @Override
    public ToolResult run() {
        if (path == null || path.isBlank()) return ToolResult.error("path is required.");
        if (row == null) return ToolResult.error("row is required; use null to clear the highlight.");
        if (!row.isNull() && (!row.isIntegralNumber() || !row.canConvertToInt() || row.intValue() < 1)) {
            return ToolResult.error("row must be a positive 1-based integer or null.");
        }
        if (reveal != null && !reveal.isBoolean()) return ToolResult.error("reveal must be a boolean.");
        requestedRow = row.isNull() ? null : row.intValue();
        shouldReveal = reveal == null || reveal.booleanValue();
        log.trace("guided_reading_highlight_row: session={}, path={}, row={}, reveal={}",
                binding.sessionId(), path, requestedRow, shouldReveal);
        try {
            resolvedPath = binding.registry().resolve(path);
            Display display = binding.app().getDisplay();
            if (display == null || display.isDisposed()) return ToolResult.error("Editor display is unavailable.");
            display.syncExec(this::applyOnDisplay);
            notifyExecuted();
            return result;
        } catch (Exception ex) {
            log.warn("Cannot highlight Elog row: {}", ex.getMessage());
            return ToolResult.error(ex.getMessage() == null ? ex.toString() : ex.getMessage());
        }
    }

    private void applyOnDisplay() {
        try {
            ElogEditorSubapp editor = binding.app().getSubapp(ElogEditorSubapp.class);
            if (editor == null) throw new IllegalStateException("ElogEditor subapp is not enabled.");
            ElogEditorSubapp.HighlightResult highlighted =
                    editor.highlightRow(resolvedPath, binding.sessionId(), requestedRow, shouldReveal);
            ObjectNode response = JSON.createObjectNode();
            response.put("path", resolvedPath.toString());
            if (requestedRow == null) response.putNull("row");
            else response.put("row", requestedRow);
            response.put("lineCount", highlighted.lineCount());
            response.put("rowText", highlighted.rowText());
            response.put("revealed", requestedRow != null && shouldReveal);
            result = ToolResult.success(response.toString());
        } catch (Exception ex) {
            log.debug("Elog row highlight rejected: {}", ex.getMessage());
            result = ToolResult.error(ex.getMessage() == null ? ex.toString() : ex.getMessage());
        }
    }
}
