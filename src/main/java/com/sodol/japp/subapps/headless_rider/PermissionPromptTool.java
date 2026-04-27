package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.dscw.mcp.tools.McpTool;
import com.sodol.dscw.mcp.tools.ToolResult;
import com.sodol.dscw.mcp.tools.ToolSchema;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP tool that handles permission prompts from Claude Code.
 * Used with --permission-prompt-tool to intercept AskUserQuestion and tool approvals.
 * Shows an SWT dialog on the UI thread, blocks until user responds.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class PermissionPromptTool extends McpTool {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Display display;

    @JsonProperty(required = true)
    @JsonPropertyDescription("The tool name requesting permission")
    private String tool_name;

    @JsonProperty(required = true)
    @JsonPropertyDescription("The tool input as JSON")
    private JsonNode input;

    public PermissionPromptTool(Display display) {
        super(null);
        this.display = display;
    }

    public static ToolSchema schema() {
        ObjectNode props = JSON.createObjectNode();

        ObjectNode toolNameProp = props.putObject("tool_name");
        toolNameProp.put("type", "string");
        toolNameProp.put("description", "The tool name requesting permission");

        ObjectNode inputProp = props.putObject("input");
        inputProp.put("type", "object");
        inputProp.put("description", "The tool input");

        ObjectNode inputSchema = JSON.createObjectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", props);
        inputSchema.putArray("required").add("tool_name").add("input");

        return new ToolSchema("permission_prompt",
                "Handle permission prompts and user questions from Claude Code.",
                inputSchema);
    }

    @Override
    public String getToolName() {
        return "permission_prompt";
    }

    @Override
    public ToolResult run() {
        log.info("Permission prompt: tool={}", tool_name);

        if ("AskUserQuestion".equals(tool_name)) {
            return handleAskUserQuestion();
        } else {
            return handleToolApproval();
        }
    }

    private ToolResult handleAskUserQuestion() {
        JsonNode questionsNode = input.path("questions");
        if (!questionsNode.isArray() || questionsNode.isEmpty()) {
            return ToolResult.error("No questions provided");
        }

        Map<String, String> answers = new LinkedHashMap<>();

        // Block MCP thread while SWT dialog runs on UI thread
        display.syncExec(() -> {
            Shell shell = new Shell(display.getActiveShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
            shell.setText("Claude has a question");
            shell.setLayout(new GridLayout(1, false));

            List<QuestionUI> questionUIs = new ArrayList<>();

            for (JsonNode q : questionsNode) {
                String questionText = q.path("question").asText("");
                String header = q.path("header").asText("");
                boolean multiSelect = q.path("multiSelect").asBoolean(false);
                JsonNode options = q.path("options");

                // Header + question
                Label headerLabel = new Label(shell, SWT.NONE);
                headerLabel.setText(header + ": " + questionText);
                headerLabel.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

                QuestionUI qUI = new QuestionUI(questionText);

                if (multiSelect) {
                    // Checkboxes
                    for (JsonNode opt : options) {
                        Button cb = new Button(shell, SWT.CHECK);
                        cb.setText(opt.path("label").asText("") + " — " + opt.path("description").asText(""));
                        cb.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
                        cb.setData("label", opt.path("label").asText(""));
                        qUI.buttons.add(cb);
                    }
                } else {
                    // Radio buttons
                    for (JsonNode opt : options) {
                        Button rb = new Button(shell, SWT.RADIO);
                        rb.setText(opt.path("label").asText("") + " — " + opt.path("description").asText(""));
                        rb.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
                        rb.setData("label", opt.path("label").asText(""));
                        qUI.buttons.add(rb);
                    }
                }

                // "Other" text field
                Composite otherRow = new Composite(shell, SWT.NONE);
                otherRow.setLayout(new GridLayout(2, false));
                otherRow.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

                Button otherBtn = new Button(otherRow, multiSelect ? SWT.CHECK : SWT.RADIO);
                otherBtn.setText("Other:");
                qUI.buttons.add(otherBtn);
                otherBtn.setData("label", null); // marker for "other"

                Text otherText = new Text(otherRow, SWT.BORDER);
                otherText.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
                qUI.otherText = otherText;
                qUI.otherButton = otherBtn;
                qUI.multiSelect = multiSelect;

                // Separator between questions
                Label sep = new Label(shell, SWT.SEPARATOR | SWT.HORIZONTAL);
                sep.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

                questionUIs.add(qUI);
            }

            // OK button
            Button okButton = new Button(shell, SWT.PUSH);
            okButton.setText("OK");
            okButton.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, false, false));
            okButton.addListener(SWT.Selection, e -> {
                // Collect answers
                for (QuestionUI qUI : questionUIs) {
                    List<String> selected = new ArrayList<>();
                    boolean otherSelected = false;

                    for (Button btn : qUI.buttons) {
                        if (btn.getSelection()) {
                            String label = (String) btn.getData("label");
                            if (label == null) {
                                otherSelected = true;
                            } else {
                                selected.add(label);
                            }
                        }
                    }

                    if (otherSelected && qUI.otherText != null) {
                        String otherVal = qUI.otherText.getText().trim();
                        if (!otherVal.isEmpty()) {
                            selected.add(otherVal);
                        }
                    }

                    answers.put(qUI.questionText, String.join(", ", selected));
                }
                shell.dispose();
            });

            shell.setDefaultButton(okButton);
            shell.pack();
            // Clamp to 85% of monitor client area so question lists with long options don't overflow the screen.
            var monitorCa = (display.getActiveShell() != null
                    ? display.getActiveShell().getMonitor()
                    : display.getPrimaryMonitor()).getClientArea();
            int maxW = (int)(monitorCa.width * 0.85);
            int maxH = (int)(monitorCa.height * 0.85);
            var packedSize = shell.getSize();
            shell.setSize(Math.min(packedSize.x, maxW), Math.min(packedSize.y, maxH));
            shell.setMinimumSize(450, 200);
            if (shell.getSize().x < 450) shell.setSize(450, shell.getSize().y);

            // Center
            Shell parent = display.getActiveShell();
            if (parent != null) {
                var pb = parent.getBounds();
                var ss = shell.getSize();
                shell.setLocation(pb.x + (pb.width - ss.x) / 2, pb.y + (pb.height - ss.y) / 2);
            }

            shell.open();
            while (!shell.isDisposed()) {
                if (!display.readAndDispatch()) display.sleep();
            }
        });

        // Build response
        try {
            ObjectNode response = JSON.createObjectNode();
            ObjectNode updatedInput = JSON.createObjectNode();
            updatedInput.set("questions", input.path("questions"));
            ObjectNode answersNode = updatedInput.putObject("answers");
            for (var entry : answers.entrySet()) {
                answersNode.put(entry.getKey(), entry.getValue());
            }
            response.put("behavior", "allow");
            response.set("updatedInput", updatedInput);
            return ToolResult.success(JSON.writeValueAsString(response));
        } catch (Exception e) {
            log.error("Failed to build AskUserQuestion response", e);
            return ToolResult.error("Failed to build response: " + e.getMessage());
        }
    }

    private ToolResult handleToolApproval() {
        final boolean[] allowed = {false};
        final String[] reason = {""};

        display.syncExec(() -> {
            Shell shell = new Shell(display.getActiveShell(), SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
            shell.setText("Permission Request");
            shell.setLayout(new GridLayout(1, false));

            Label toolLabel = new Label(shell, SWT.NONE);
            toolLabel.setText("Tool: " + tool_name);
            toolLabel.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

            Text inputText = new Text(shell, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY | SWT.V_SCROLL | SWT.WRAP);
            GridData inputData = new GridData(SWT.FILL, SWT.FILL, true, true);
            inputData.heightHint = 120;
            inputData.widthHint = 600;
            inputText.setLayoutData(inputData);
            try {
                inputText.setText(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(input));
            } catch (Exception e) {
                inputText.setText(input.toString());
            }

            Composite buttonBar = new Composite(shell, SWT.NONE);
            buttonBar.setLayout(new GridLayout(2, true));
            buttonBar.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, false, false));

            Button allowBtn = new Button(buttonBar, SWT.PUSH);
            allowBtn.setText("Allow");
            allowBtn.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
            allowBtn.addListener(SWT.Selection, e -> {
                allowed[0] = true;
                shell.dispose();
            });

            Button denyBtn = new Button(buttonBar, SWT.PUSH);
            denyBtn.setText("Deny");
            denyBtn.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
            denyBtn.addListener(SWT.Selection, e -> {
                allowed[0] = false;
                reason[0] = "User denied";
                shell.dispose();
            });

            shell.setDefaultButton(allowBtn);
            shell.pack();
            // Clamp to 85% of monitor client area so giant tool inputs (e.g. ExitPlanMode) don't overflow the screen.
            var monitorCa = (display.getActiveShell() != null
                    ? display.getActiveShell().getMonitor()
                    : display.getPrimaryMonitor()).getClientArea();
            int maxW = (int)(monitorCa.width * 0.85);
            int maxH = (int)(monitorCa.height * 0.85);
            var packedSize = shell.getSize();
            shell.setSize(Math.min(packedSize.x, maxW), Math.min(packedSize.y, maxH));
            shell.setMinimumSize(400, 250);
            if (shell.getSize().x < 400) shell.setSize(400, shell.getSize().y);

            Shell parent = display.getActiveShell();
            if (parent != null) {
                var pb = parent.getBounds();
                var ss = shell.getSize();
                shell.setLocation(pb.x + (pb.width - ss.x) / 2, pb.y + (pb.height - ss.y) / 2);
            }

            shell.open();
            while (!shell.isDisposed()) {
                if (!display.readAndDispatch()) display.sleep();
            }
        });

        try {
            ObjectNode response = JSON.createObjectNode();
            if (allowed[0]) {
                response.put("behavior", "allow");
                response.set("updatedInput", input);
            } else {
                response.put("behavior", "deny");
                response.put("message", reason[0]);
            }
            return ToolResult.success(JSON.writeValueAsString(response));
        } catch (Exception e) {
            log.error("Failed to build permission response", e);
            return ToolResult.error("Failed: " + e.getMessage());
        }
    }

    private static class QuestionUI {
        final String questionText;
        final List<Button> buttons = new ArrayList<>();
        Text otherText;
        Button otherButton;
        boolean multiSelect;

        QuestionUI(String questionText) {
            this.questionText = questionText;
        }
    }
}
