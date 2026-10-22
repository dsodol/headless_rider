package com.sodol.japp.subapps.ucai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.subapps.codex_ui.CodexAppServerClient;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.ScrolledComposite;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Native modal prompts for the programmatic agents; no implicit approvals. */
public final class AgentRequestDialog {
    private final Shell shell;
    private final JsonNode request;
    private final Consumer<JsonNode> answer;
    private final Composite content;
    private final Composite buttons;
    private final Map<String, Control> questions = new LinkedHashMap<>();
    private final List<FormField> form = new ArrayList<>();
    private final Label error;
    private boolean resolved;

    private record FormField(String name, JsonNode schema, Control control, boolean required) { }

    public AgentRequestDialog(Shell parent, JsonNode request, Consumer<JsonNode> answer) {
        this(parent, request, answer, null);
    }

    public AgentRequestDialog(Shell parent, JsonNode request, Consumer<JsonNode> answer, final Runnable stop) {
        this.request = request;
        this.answer = answer;
        shell = new Shell(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        String agent = request.path("method").asText().startsWith("claude/") ? "Claude Code"
                : request.path("method").asText().startsWith("anthropic/") ? "Claude API"
                : request.path("method").asText().startsWith("qwen/") ? "Qwen" : "Codex";
        shell.setText(agent + " — Your response");
        shell.setLayout(new GridLayout(1, false));
        ScrolledComposite scroller = new ScrolledComposite(shell, SWT.V_SCROLL);
        scroller.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        scroller.setExpandHorizontal(true);
        scroller.setExpandVertical(true);
        content = new Composite(scroller, SWT.NONE);
        content.setLayout(new GridLayout(1, false));
        scroller.setContent(content);
        JsonNode params = request.path("params");
        String method = request.path("method").asText();
        error = new Label(shell, SWT.WRAP);
        error.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        buttons = new Composite(shell, SWT.NONE);
        buttons.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, false, false));
        buttons.setLayout(new GridLayout(4, true));
        switch (method) {
            case "claude/can_use_tool" -> {
                if ("AskUserQuestion".equals(params.path("tool_name").asText())) {
                    for (JsonNode question : params.path("input").path("questions")) {
                        label(question.path("header").asText() + "\n" + question.path("question").asText());
                        Combo choices = new Combo(content, SWT.DROP_DOWN);
                        for (JsonNode option : question.path("options")) {
                            choices.add(option.path("label").asText());
                            if (!option.path("description").asText().isBlank())
                                label(option.path("label").asText() + " — " + option.path("description").asText());
                        }
                        if (question.path("multiSelect").asBoolean()) label("You can enter several choices, separated by commas.");
                        choices.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
                        questions.put(question.path("question").asText(), choices);
                    }
                    button("Submit", new Runnable() {
                        @Override public void run() {
                            ObjectNode input = (ObjectNode) params.path("input").deepCopy();
                            ObjectNode answers = input.putObject("answers");
                            for (var entry : questions.entrySet()) {
                                String value = ((Combo) entry.getValue()).getText();
                                if (value.isBlank()) { error.setText("Answer each question before submitting."); return; }
                                answers.put(entry.getKey(), value);
                            }
                            complete(com.sodol.japp.subapps.headless_rider.ClaudeCodeClient.allow(input, null));
                        }
                    });
                    button("Cancel", this::cancel);
                } else {
                    label("Claude Code requests permission to use " + params.path("tool_name").asText() + ".");
                    details(params);
                    button("Allow once", new Runnable() {
                        @Override public void run() {
                            complete(com.sodol.japp.subapps.headless_rider.ClaudeCodeClient.allow(null, null));
                        }
                    });
                    button("Decline", new Runnable() {
                        @Override public void run() {
                            complete(com.sodol.japp.subapps.headless_rider.ClaudeCodeClient.deny("Declined by the user.", false));
                        }
                    });
                    button("Cancel turn", this::cancel);
                }
            }
            case "item/commandExecution/requestApproval", "item/fileChange/requestApproval" -> {
                label(params.path("reason").asText("Codex requests approval for this action."));
                JsonNode network = params.path("networkApprovalContext");
                if (!network.isMissingNode() && !network.isNull())
                    label("Network access: " + network.path("protocol").asText() + " " + network.path("host").asText());
                details(params);
                decision("Allow once", "accept", params);
                decision("Allow for session", "acceptForSession", params);
                decision("Decline", "decline", params);
                decision("Cancel turn", "cancel", params);
            }
            case "qwen/tool_approval", "anthropic/tool_approval" -> {
                label((method.startsWith("qwen/") ? "Qwen" : "Claude") + " requests to run the UCAI tool " + params.path("tool").asText() + ".");
                details(params.path("arguments"));
                decision("Allow once", "accept", params);
                decision("Allow tool for session", "acceptForSession", params);
                decision("Decline", "decline", params);
                decision("Cancel turn", "cancel", params);
            }
            case "item/permissions/requestApproval" -> {
                label(params.path("reason").asText("Codex requests additional access."));
                details(params.path("permissions"));
                button("Allow for turn", new Runnable() {
                    @Override public void run() {
                        ObjectNode result = obj().put("scope", "turn");
                        result.set("permissions", params.path("permissions"));
                        complete(result);
                    }
                });
                button("Decline", new Runnable() {
                    @Override public void run() { complete(obj().set("permissions", obj())); }
                });
            }
            case "item/tool/requestUserInput", "tool/requestUserInput" -> {
                for (JsonNode question : params.path("questions")) {
                    label(question.path("header").asText() + "\n" + question.path("question").asText());
                    Control field;
                    if (question.path("isSecret").asBoolean()) {
                        field = new Text(content, SWT.BORDER | SWT.SINGLE | SWT.PASSWORD);
                    } else {
                        Combo choices = new Combo(content, SWT.DROP_DOWN);
                        for (JsonNode option : question.path("options")) {
                            choices.add(option.path("label").asText());
                            if (!option.path("description").asText().isBlank())
                                label(option.path("label").asText() + " — " + option.path("description").asText());
                        }
                        choices.setText("");
                        field = choices;
                    }
                    field.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
                    questions.put(question.path("id").asText(), field);
                }
                button("Submit", this::submitQuestions);
                button("Cancel", this::cancel);
            }
            case "mcpServer/elicitation/request", "claude/elicitation" -> {
                label(params.path("message").asText());
                if ("url".equals(params.path("mode").asText())) {
                    Link link = new Link(content, SWT.WRAP);
                    link.setText("<a>Open requested page</a>");
                    link.setToolTipText(params.path("url").asText());
                    link.addListener(SWT.Selection, new Listener() {
                        @Override public void handleEvent(Event event) {
                            String url = params.path("url").asText();
                            if (url.startsWith("https://") || url.startsWith("http://"))
                                org.eclipse.swt.program.Program.launch(url);
                        }
                    });
                    label(params.path("url").asText());
                    button("Completed", new Runnable() {
                        @Override public void run() { complete(obj().put("action", "accept").putNull("content")); }
                    });
                } else {
                    buildForm(params.has("requestedSchema") ? params.path("requestedSchema") : params.path("requested_schema"));
                    button("Submit", this::submitForm);
                }
                button("Decline", new Runnable() {
                    @Override public void run() { complete(obj().put("action", "decline").putNull("content")); }
                });
                button("Cancel", this::cancel);
            }
            default -> throw new IllegalArgumentException("Unsupported agent request.");
        }
        if (stop != null) button("Stop agent", new Runnable() {
            @Override public void run() { dismiss(); stop.run(); }
        });
        scroller.setMinSize(content.computeSize(620, SWT.DEFAULT));
        shell.setMinimumSize(440, 300);
        var area = parent.getMonitor().getClientArea();
        shell.setSize(Math.min(700, area.width), Math.min(620, area.height));
        var bounds = parent.getBounds();
        shell.setLocation(Math.max(area.x, Math.min(bounds.x + 30, area.x + area.width - shell.getSize().x)),
                Math.max(area.y, Math.min(bounds.y + 30, area.y + area.height - shell.getSize().y)));
        shell.addListener(SWT.Close, new Listener() {
            @Override public void handleEvent(Event event) {
                event.doit = false;
                cancel();
            }
        });
    }

    private void details(JsonNode node) {
        Text text = new Text(content, SWT.BORDER | SWT.MULTI | SWT.WRAP | SWT.V_SCROLL | SWT.READ_ONLY);
        text.setText(describe(node, ""));
        GridData data = new GridData(SWT.FILL, SWT.FILL, true, true);
        data.heightHint = 250;
        text.setLayoutData(data);
    }

    private static String describe(JsonNode node, String prefix) {
        StringBuilder text = new StringBuilder();
        if (node.isObject()) {
            var fields = node.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                if (List.of("threadId", "turnId", "itemId", "availableDecisions", "environmentId").contains(field.getKey())) continue;
                text.append(describe(field.getValue(), prefix.isEmpty() ? field.getKey() : prefix + " / " + field.getKey()));
            }
        } else if (node.isArray()) {
            for (JsonNode entry : node) text.append(describe(entry, prefix));
        } else if (!node.isNull() && !node.isMissingNode()) {
            text.append(prefix).append(": ").append(node.asText()).append("\n\n");
        }
        return text.toString();
    }

    private void label(String text) {
        Label label = new Label(content, SWT.WRAP);
        label.setText(text);
        label.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
    }

    private void decision(String label, final String decision, JsonNode params) {
        JsonNode available = params.path("availableDecisions");
        if (available.isArray() && !available.isEmpty()) {
            boolean found = false;
            for (JsonNode value : available) if (value.isTextual() && decision.equals(value.asText())) found = true;
            if (!found) return;
        }
        button(label, new Runnable() {
            @Override public void run() { complete(obj().put("decision", decision)); }
        });
    }

    private Button button(String text, final Runnable action) {
        Button button = new Button(buttons, SWT.PUSH);
        button.setText(text);
        button.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { action.run(); }
        });
        return button;
    }

    private void submitQuestions() {
        ObjectNode result = obj();
        ObjectNode values = result.putObject("answers");
        for (var entry : questions.entrySet()) {
            String value = entry.getValue() instanceof Text text ? text.getText() : ((Combo) entry.getValue()).getText();
            if (value.isEmpty()) { error.setText("Answer each question before submitting."); return; }
            values.putObject(entry.getKey()).putArray("answers").add(value);
        }
        complete(result);
    }

    private void buildForm(JsonNode schema) {
        var properties = schema.path("properties").fields();
        while (properties.hasNext()) {
            var entry = properties.next();
            String name = entry.getKey();
            JsonNode field = entry.getValue();
            boolean required = false;
            for (JsonNode value : schema.path("required")) if (name.equals(value.asText())) required = true;
            label(field.path("title").asText(name) + (required ? " *" : ""));
            if (field.has("description")) label(field.path("description").asText());
            Control control;
            if (field.path("enum").isArray()) {
                Combo combo = new Combo(content, SWT.DROP_DOWN | SWT.READ_ONLY);
                combo.add("");
                for (JsonNode value : field.path("enum")) combo.add(value.asText());
                combo.select(0);
                control = combo;
            } else if ("boolean".equals(field.path("type").asText())) {
                Combo combo = new Combo(content, SWT.DROP_DOWN | SWT.READ_ONLY);
                combo.setItems("", "Yes", "No");
                combo.select(0);
                control = combo;
            } else if (List.of("string", "integer", "number").contains(field.path("type").asText())) {
                Text text = new Text(content, SWT.BORDER | SWT.SINGLE);
                control = text;
            } else {
                label("This form field is not supported: " + name + ". You can decline or cancel the request.");
                control = new Text(content, SWT.BORDER | SWT.READ_ONLY);
                control.setEnabled(false);
            }
            control.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
            form.add(new FormField(name, field, control, required));
        }
    }

    private void submitForm() {
        try {
            ObjectNode values = obj();
            for (FormField field : form) {
                if (!field.control().isEnabled()) throw new IllegalArgumentException("This form contains an unsupported field.");
                String value = field.control() instanceof Text text ? text.getText() : ((Combo) field.control()).getText();
                if (value.isEmpty()) {
                    if (field.required()) throw new IllegalArgumentException("Enter " + field.name() + ".");
                    continue;
                }
                if (field.schema().path("enum").isArray()) {
                    int index = ((Combo) field.control()).getSelectionIndex() - 1;
                    values.set(field.name(), field.schema().path("enum").get(index));
                } else switch (field.schema().path("type").asText()) {
                    case "boolean" -> values.put(field.name(), "Yes".equals(value));
                    case "integer" -> values.put(field.name(), Long.parseLong(value));
                    case "number" -> values.put(field.name(), new java.math.BigDecimal(value));
                    default -> values.put(field.name(), value);
                }
            }
            ObjectNode result = obj().put("action", "accept");
            result.set("content", values);
            complete(result);
        } catch (Exception failure) { error.setText(failure.getMessage()); }
    }

    private void cancel() {
        String method = request.path("method").asText();
        if (method.equals("claude/can_use_tool")) complete(com.sodol.japp.subapps.headless_rider.ClaudeCodeClient.deny("Cancelled by the user.", true));
        else if (method.contains("requestUserInput")) complete(obj().set("answers", obj()));
        else if (method.contains("elicitation")) complete(obj().put("action", "cancel").putNull("content"));
        else if (method.contains("permissions")) complete(obj().set("permissions", obj()));
        else complete(obj().put("decision", "cancel"));
    }

    private void complete(JsonNode result) {
        if (resolved) return;
        resolved = true;
        answer.accept(result);
        shell.dispose();
    }

    public JsonNode id() { return request.path("id"); }
    public void open() { shell.open(); }
    public boolean isDisposed() { return shell.isDisposed(); }
    public void dismiss() {
        resolved = true;
        if (!shell.isDisposed()) shell.dispose();
    }
    private static ObjectNode obj() { return CodexAppServerClient.obj(); }
}
