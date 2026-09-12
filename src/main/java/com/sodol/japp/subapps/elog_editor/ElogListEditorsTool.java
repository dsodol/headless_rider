package com.sodol.japp.subapps.elog_editor;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.dscw.mcp.tools.McpTool;
import com.sodol.dscw.mcp.tools.ToolResult;
import com.sodol.dscw.mcp.tools.ToolSchema;
import com.sodol.infra.SandboxRegistry;
import com.sodol.infra.SandboxViolationException;
import com.sodol.japp.core.App;
import org.eclipse.swt.widgets.Display;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Path;

/** Enumerates editors already opted into guided reading with the calling MCP session. */
public final class ElogListEditorsTool extends McpTool {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();

    @JsonIgnore private final SandboxRegistry registry;
    @JsonIgnore private final App app;
    @JsonIgnore private final String sessionId;
    private ToolResult result;

    ElogListEditorsTool(SandboxRegistry registry, App app, String sessionId) {
        super(null);
        this.registry = registry;
        this.app = app;
        this.sessionId = sessionId;
    }

    public static ToolSchema schema() {
        ObjectNode input = JSON.createObjectNode();
        input.put("type", "object");
        input.putObject("properties");
        input.put("additionalProperties", false);
        return new ToolSchema("guided_reading_list_editors",
                "List open ElogEditor documents that allow guided reading by this MCP session: "
                + "MCP mode enabled, this live chat selected, and path accessible in this session's file sandbox. "
                + "Returns editors with path, title, editorType, lineCount, highlightedRow (1-based or null), "
                + "and visible. Includes background tabs. Counts describe current editor buffers; this tool "
                + "does not reload, activate, or change them. Pass a returned path to guided_reading_highlight_row. "
                + "Returns an empty editors array when no eligible editors are open.",
                input, ToolSchema.Hints.READ_ONLY);
    }

    @Override
    public String getToolName() { return "guided_reading_list_editors"; }

    @Override
    public ToolResult run() {
        log.trace("guided_reading_list_editors: session={}", sessionId);
        try {
            Display display = app.getDisplay();
            if (display == null || display.isDisposed()) return ToolResult.error("Editor display is unavailable.");
            display.syncExec(this::collectOnDisplay);
            notifyExecuted();
            return result;
        } catch (Exception ex) {
            log.warn("Cannot enumerate guided reading editors: {}", ex.getMessage());
            return ToolResult.error(ex.getMessage() == null ? ex.toString() : ex.getMessage());
        }
    }

    private void collectOnDisplay() {
        ObjectNode response = JSON.createObjectNode();
        ArrayNode editors = response.putArray("editors");
        ElogEditorSubapp owner = app.getSubapp(ElogEditorSubapp.class);
        if (owner != null) {
            for (ElogEditorFrame frame : owner.guidedReadingEditors(sessionId)) {
                Path path;
                try {
                    path = registry.resolve(frame.filePath.toString());
                } catch (SandboxViolationException ex) {
                    log.debug("Guided reading editor outside session roots: {}", frame.filePath);
                    continue;
                }
                ObjectNode editor = editors.addObject();
                editor.put("path", path.toString());
                editor.put("title", frame.getTitle());
                editor.put("editorType", "ElogEditor");
                editor.put("lineCount", frame.lineCount());
                Integer highlightedRow = frame.highlightedRow();
                if (highlightedRow == null) editor.putNull("highlightedRow");
                else editor.put("highlightedRow", highlightedRow);
                editor.put("visible", frame.getFrameState().isVisible());
            }
        }
        result = ToolResult.success(response.toString());
        log.debug("Listed {} guided reading editors for {}", editors.size(), sessionId);
    }
}
