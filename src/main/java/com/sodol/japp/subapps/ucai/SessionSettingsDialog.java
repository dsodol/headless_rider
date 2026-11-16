package com.sodol.japp.subapps.ucai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.japp.core.cfg.DS_ORM;
import com.sodol.japp.core.cfg.DS_SingleRowCfg;
import com.sodol.ucai.codex.CodexConfig;
import com.sodol.ucai.codex_terminal.CodexTerminalConfig;
import com.sodol.ucai.claude.ClaudeConfig;
import com.sodol.ucai.qwen.QwenConfig;
import com.sodol.ucai.anthropic.AnthropicConfig;
import com.sodol.japp.subapps.headless_rider.BuiltinToolsSelector;
import com.sodol.ucai.session.AgentModels;
import com.sodol.ucai.session.AgentType;
import com.sodol.ucai.session.SessionConfig;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Shared create/properties dialog. Edits stay open until the PostgreSQL save succeeds. */
public final class SessionSettingsDialog implements DS_SingleRowCfg {
    public interface SaveAction { void save(SessionSettingsDialog dialog); }
    /**
     * Reads the agent's own model catalogue: a session asks its running agent; creation starts the
     * selected agent just long enough to answer, with this dialog's settings.
     */
    public interface ModelSource {
        void models(AgentType type, java.util.function.Consumer<List<AgentModels.Choice>> done,
                    java.util.function.Consumer<String> failed);
    }
    /** The catalogue last read for an agent, so switching agents keeps showing real models. */
    public interface CatalogueSource { List<AgentModels.Choice> catalogue(AgentType type); }
    @DS_ORM protected int dialogWidth = 720;
    @DS_ORM protected int dialogHeight = 740;
    @DS_ORM protected int selectedTab;
    private final Shell shell;
    private SessionConfig original;
    private final Map<AgentType, SessionConfig> configs = new java.util.EnumMap<>(AgentType.class);
    @DS_ORM protected String selectedAgent = AgentType.CODEX.id;
    private AgentType type;
    private final Map<AgentType, Button> radios = new java.util.EnumMap<>(AgentType.class);
    private Button enableThinking, parallelToolCalls, promptCaching;
    private Combo thinkingMode, thinkingDisplay;
    private Text thinkingBudget, maxTokens, temperature, maxToolRounds, contextWindow, baseUrl, betaHeaders;
    private Composite nativeOptions, toolsTab;
    private Combo builtinMode, webSearch;
    private BuiltinToolsSelector builtinSelector;
    private Button nativeReadImages, addReadDirectory;
    private Text nativeReadPatterns;
    private Button disableShellTools, mcpDesktopTools, autoApproveMcpTools;
    private Button strictMcpConfig, debug, channelEnabled, autoApproveSelectedTools;
    private Combo promptMode, homeMode;
    private Text homeDirectory, mcpPort, allowedTools, disallowedTools, settingSources, inlineSettings, nativeDirectories, externalMcp, nativeOptionsJson;
    private Composite claudeSettings;
    private final List<org.eclipse.swt.custom.ScrolledComposite> scrolls = new ArrayList<>();
    private final Map<String, String> systems;
    private final SaveAction save;
    private final boolean creating;
    private TabFolder tabs;
    private Text name, directory, instructions, systemBody, initialBody, mcpDirectories;
    private Combo model, effort, sandbox, approval, permissionMode, systemName, initialName, mcpTools;
    private Button ok, cancel, refreshModels;
    private List<AgentModels.Choice> modelChoices;
    private ModelSource modelSource;
    private CatalogueSource catalogueSource;
    private boolean busy;

    public SessionSettingsDialog(Shell parent, String title, String sessionName, String cwd,
                                 SessionConfig config, Map<String, String> systems, boolean creating, SaveAction save) {
        this(parent, title, sessionName, cwd, Map.of(AgentType.of(config), config), systems, creating, save);
    }

    public SessionSettingsDialog(Shell parent, String title, String sessionName, String cwd,
                                 Map<AgentType, SessionConfig> configs, Map<String, String> systems, boolean creating, SaveAction save) {
        loadCfg();
        this.configs.putAll(configs);
        type = configs.keySet().iterator().next();
        for (AgentType candidate : configs.keySet()) if (candidate.id.equals(selectedAgent)) type = candidate;
        SessionConfig config = configs.get(type);
        this.original = config;
        this.systems = new LinkedHashMap<>(systems);
        if (!config.systemPromptName.isBlank()) this.systems.putIfAbsent(config.systemPromptName, config.systemPrompt);
        this.creating = creating;
        this.save = save;
        shell = new Shell(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE);
        shell.setText(title);
        shell.setLayout(new GridLayout(1, false));
        tabs = new TabFolder(shell, SWT.NONE);
        tabs.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        Composite general = tab("General");
        label(general, "Agent");
        Composite agents = new Composite(general, SWT.NONE);
        agents.setLayout(new GridLayout(AgentType.values().length, false));
        agents.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        Listener selectAgent = new Listener() {
            @Override public void handleEvent(Event event) {
                Button selected = (Button) event.widget;
                if (selected.getSelection()) switchAgent((AgentType) selected.getData());
            }
        };
        for (AgentType agent : AgentType.values()) {
            Button radio = new Button(agents, SWT.RADIO);
            radio.setText(switch (agent) {
                case CODEX -> "Codex (OpenAI)";
                case CODEX_TERMINAL -> "Codex CLI in a terminal (OpenAI)";
                case CLAUDE -> "Claude Code (Anthropic)";
                case ANTHROPIC -> "Claude API (Anthropic)";
                case QWEN -> "Qwen (Alibaba Cloud API)";
            });
            radio.setData(agent);
            radio.setSelection(type == agent);
            radio.setEnabled(creating && configs.containsKey(agent));
            radio.addListener(SWT.Selection, selectAgent);
            radios.put(agent, radio);
        }
        name = text(general, "Name", sessionName == null ? type.label : sessionName, false);
        name.setEditable(creating);
        directory = text(general, "Working directory", cwd, false);
        directory.setEditable(creating);
        if (creating) button(general, "Browse...", this::browseDirectory);
        hint(general, "Required. Prefilled only when this project has a primary directory.");
        label(general, "Model");
        Composite modelRow = new Composite(general, SWT.NONE);
        GridLayout modelLayout = new GridLayout(2, false);
        modelLayout.marginWidth = modelLayout.marginHeight = 0;
        modelRow.setLayout(modelLayout);
        modelRow.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        // Editable: any model name the agent accepts can be typed, as in HR's Codex dialog.
        model = new Combo(modelRow, SWT.DROP_DOWN);
        model.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        refreshModels = button(modelRow, "Refresh", this::readModelCatalogue);
        refreshModels.setEnabled(false);
        refreshModels.setToolTipText("Ask the agent for its current model list. Without a running session, the agent is started briefly to answer.");
        modelChoices = AgentModels.fallback(type);
        fillModels(config.model);
        Listener modelChanged = new Listener() {
            @Override public void handleEvent(Event event) { updateEffortChoices(); }
        };
        model.addListener(SWT.Selection, modelChanged);
        model.addListener(SWT.Modify, modelChanged);
        nativeOptions = new Composite(general, SWT.NONE);
        nativeOptions.setLayout(new GridLayout(2, false));
        GridData nativeData = new GridData(SWT.FILL, SWT.TOP, true, false);
        nativeData.horizontalSpan = 2;
        nativeOptions.setLayoutData(nativeData);
        agentOptions(config);
        instructions = text(general, "Project instructions", config.instructions, true);
        hint(general, "Session settings are a copy of the effective project defaults. Changes apply on the next connection.");

        Composite prompts = tab("Prompts");
        systemName = combo(prompts, "System prompt", names(this.systems), config.systemPromptName);
        systemBody = text(prompts, "System prompt text", config.systemPrompt, true);
        promptMode = combo(prompts, "Apply system prompt", List.of("none", "append", "replace"), config.systemPromptMode);
        hint(prompts, "None retains the text without applying it. Append adds to native instructions; Replace supplies custom base instructions.");
        systemName.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { systemBody.setText(SessionSettingsDialog.this.systems.getOrDefault(choice(systemName), "")); }
        });
        initialName = combo(prompts, "Initial prompt", names(config.initialPrompts), config.initialPromptName);
        initialBody = text(prompts, "Initial prompt text", config.initialPrompt, true);
        initialName.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { initialBody.setText(original.initialPrompts.getOrDefault(choice(initialName), "")); }
        });
        hint(prompts, creating ? "The initial prompt becomes an editable draft. Send it when ready."
                : "Initial prompt settings are retained with this session. Insert prompts from the chat context menu.");

        Composite mcp = tab("MCP");
        mcpTools = combo(mcp, "HR MCP tools", List.of("Off", "Read tools", "Development tools"),
                !config.mcpEnabled ? "Off" : config.developmentTools ? "Development tools" : "Read tools");
        mcpDesktopTools = check(mcp, "Enable desktop integration tools (including guided reading)", config.mcpDesktopTools);
        autoApproveMcpTools = check(mcp, "Pre-approve this session's UCAI MCP tools (HR default)", config.autoApproveMcpTools);
        mcpPort = text(mcp, "MCP port (0 = automatic)", Integer.toString(config.mcpPort), false);
        hint(mcp, "Off stops UCAI's bridge and channel. Claude strict MCP mode also excludes inherited servers. Explicit external servers remain separate.");
        hint(mcp, "Read tools inspect files. Development tools also write files, run builds and applications, and provide HR's debugger tools.");
        hint(mcp, "HR MCP tools run with UCAI's permissions. The working directory and these additional directories define their file access.");
        mcpDirectories = text(mcp, "Additional directories\n(one per line)", String.join("\n", config.mcpDirectories), true);
        button(mcp, "Add directory...", this::addMcpDirectory);
        toolsTab = tab("Built-in tools");
        toolOptions(config);
        Composite profile = tab("Agent home");
        homeMode = combo(profile, "Home directory source", List.of("Application settings", "Native environment", "Custom"),
                config.agentHome == null ? "Application settings" : config.agentHome.isEmpty() ? "Native environment" : "Custom");
        homeDirectory = text(profile, "Agent home directory", config.agentHome, false);
        button(profile, "Browse...", this::browseHome);
        hint(profile, "Claude uses CLAUDE_CONFIG_DIR; Codex uses CODEX_HOME. Application defaults are in Options > UCAI > Agent home directories.");
        hint(profile, "This profile contains native settings, authentication and conversation history. It is independent of the project working directory. Changes apply on the next connection.");
        claudeSettings = tab("Native options");
        nativeSettings(config);
        updateAgentControls();

        Composite buttons = new Composite(shell, SWT.NONE);
        buttons.setLayout(new GridLayout(2, true));
        buttons.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, false, false));
        ok = button(buttons, creating ? "Create" : "Save", this::save);
        cancel = button(buttons, "Cancel", shell::dispose);
        shell.setDefaultButton(ok);
        tabs.setSelection(Math.min(selectedTab, tabs.getItemCount() - 1));
        Rectangle area = parent.getMonitor().getClientArea();
        shell.setSize(Math.min(dialogWidth, area.width), Math.min(dialogHeight, area.height));
        shell.setMinimumSize(500, 440);
        Rectangle bounds = parent.getBounds();
        Rectangle size = shell.getBounds();
        shell.setLocation(Math.max(area.x, Math.min(bounds.x + (bounds.width - size.width) / 2, area.x + area.width - size.width)),
                Math.max(area.y, Math.min(bounds.y + (bounds.height - size.height) / 2, area.y + area.height - size.height)));
        refreshScrolls();
        shell.addListener(SWT.Close, new Listener() {
            @Override public void handleEvent(Event event) { event.doit = !busy; }
        });
        shell.addListener(SWT.Dispose, new Listener() {
            @Override public void handleEvent(Event event) {
                dialogWidth = shell.getSize().x;
                dialogHeight = shell.getSize().y;
                selectedTab = tabs.getSelectionIndex();
                saveCfg();
            }
        });
    }

    private Composite tab(String title) {
        TabItem item = new TabItem(tabs, SWT.NONE);
        item.setText(title);
        final org.eclipse.swt.custom.ScrolledComposite scroll = new org.eclipse.swt.custom.ScrolledComposite(tabs, SWT.V_SCROLL | SWT.H_SCROLL);
        scroll.setExpandHorizontal(true);
        scroll.setExpandVertical(true);
        final Composite content = new Composite(scroll, SWT.NONE);
        content.setLayout(new GridLayout(2, false));
        scroll.setContent(content);
        scroll.addListener(SWT.Resize, new Listener() {
            @Override public void handleEvent(Event event) { scroll.setMinSize(content.computeSize(Math.max(420, scroll.getClientArea().width), SWT.DEFAULT)); }
        });
        scrolls.add(scroll);
        item.setControl(scroll);
        return content;
    }

    private void refreshScrolls() {
        for (org.eclipse.swt.custom.ScrolledComposite scroll : scrolls) {
            Control content = scroll.getContent();
            scroll.setMinSize(content.computeSize(Math.max(420, scroll.getClientArea().width), SWT.DEFAULT));
        }
    }

    private void browseHome() {
        DirectoryDialog dialog = new DirectoryDialog(shell);
        dialog.setFilterPath(homeDirectory.getText());
        String selected = dialog.open();
        if (selected != null) { homeDirectory.setText(selected); homeMode.select(2); }
    }

    /**
     * Seeds the picker with the catalogue last read from this agent, and enables Refresh when a
     * source can ask the agent for a newer one. A null source leaves Refresh disabled.
     */
    public void useModelCatalogue(CatalogueSource seed, ModelSource source) {
        catalogueSource = seed;
        modelSource = source;
        if (seed != null) {
            String selected = chosenModel();
            modelChoices = seed.catalogue(type);
            fillModels(selected);
        }
        if (refreshModels != null && !refreshModels.isDisposed()) refreshModels.setEnabled(source != null && !busy);
    }

    private List<AgentModels.Choice> seeded(AgentType agent) {
        return catalogueSource == null ? AgentModels.fallback(agent) : catalogueSource.catalogue(agent);
    }

    /**
     * Items show each model's display name with its id, e.g. "Fable 5.2 (fable)", since an alias alone
     * does not say which version it runs; the default entry names the agent it defers to.
     */
    private void fillModels(String selected) {
        String value = selected == null ? "" : selected.trim();
        model.removeAll();
        String shown = value;
        for (AgentModels.Choice choice : modelChoices) {
            model.add(AgentModels.display(type, choice));
            if (choice.id().equals(value)) shown = AgentModels.display(type, choice);
        }
        model.setText(value.isEmpty() ? AgentModels.defaultLabel(type) : shown);
        updateEffortChoices();
    }

    /** The saved value: a listed entry maps back to its id, the default entry to empty, typed text stays as typed. */
    private String chosenModel() {
        String text = model.getText().trim();
        if (text.equals(AgentModels.defaultLabel(type))) return "";
        for (AgentModels.Choice choice : modelChoices)
            if (text.equals(AgentModels.display(type, choice))) return choice.id();
        return text;
    }

    private void updateEffortChoices() {
        if (model == null || model.isDisposed()) return;
        String chosen = chosenModel();
        String described = "";
        for (AgentModels.Choice choice : modelChoices)
            if (choice.id().equals(chosen)) described = choice.description().isEmpty() ? choice.label()
                    : choice.label() + " — " + choice.description();
        model.setToolTipText(described.isEmpty() ? "Choose a listed model or type any name the agent accepts." : described);
        if (effort == null || effort.isDisposed()) return;
        select(effort, AgentModels.efforts(type, modelChoices, chosen), choice(effort));
    }

    private void readModelCatalogue() {
        if (modelSource == null || busy) return;
        refreshModels.setEnabled(false);
        refreshModels.setText("Reading…");
        modelRow().layout(true);
        final String selected = chosenModel();
        final AgentType asked = type;
        modelSource.models(type, new java.util.function.Consumer<List<AgentModels.Choice>>() {
            @Override public void accept(List<AgentModels.Choice> choices) {
                if (shell.isDisposed()) return;
                // Creation allows switching agents during a read; the list then belongs to the agent
                // switched away from, which picks it up from the saved catalogue when switched back.
                if (asked == type) {
                    modelChoices = choices;
                    fillModels(selected);
                }
                modelsRead(null);
            }
        }, new java.util.function.Consumer<String>() {
            @Override public void accept(String error) {
                if (shell.isDisposed()) return;
                modelsRead(error);
            }
        });
    }

    private void modelsRead(String error) {
        refreshModels.setText("Refresh");
        refreshModels.setEnabled(modelSource != null && !busy);
        modelRow().layout(true);
        if (error != null) failed("Could not read the model list: " + error);
    }

    private Composite modelRow() { return model.getParent(); }

    private void nativeSettings(SessionConfig config) {
        for (Control control : claudeSettings.getChildren()) control.dispose();
        if (config instanceof ClaudeConfig claude) {
            debug = check(claudeSettings, "Enable Claude native debug logging", claude.debug);
            channelEnabled = check(claudeSettings, "Enable app-to-Claude channel (requires MCP)", claude.channelEnabled);
            strictMcpConfig = check(claudeSettings, "Use only explicitly configured MCP servers (HR strict mode)", claude.strictMcpConfig);
            autoApproveSelectedTools = check(claudeSettings, "Pre-approve selected built-in tools (HR default)", claude.autoApproveSelectedTools);
            allowedTools = text(claudeSettings, "Additional allowed tools (JSON)", json(claude.allowedTools), false);
            disallowedTools = text(claudeSettings, "Disallowed tools (JSON)", json(claude.disallowedTools), false);
            settingSources = text(claudeSettings, "Setting sources (JSON)", json(claude.settingSources), false);
            hint(claudeSettings, "Lists use JSON arrays. null inherits native defaults; [] explicitly selects none. Setting sources: user, project, local.");
            nativeDirectories = text(claudeSettings, "Native additional directories (one per line)", String.join("\n", claude.additionalDirectories), true);
            inlineSettings = text(claudeSettings, "Inline Claude settings (JSON)", json(claude.settings), true);
            externalMcp = text(claudeSettings, "External MCP servers (JSON)", json(claude.mcpServers), true);
            nativeOptionsJson = text(claudeSettings, "Advanced HR client options (JSON)", json(claude.nativeOptions), true);
            hint(claudeSettings, "Advanced options: arguments, initialize, environment, controlTimeoutMs, maxLineBytes, eventQueueSize, writeQueueSize. "
                    + "Use arguments for budgets, thinking, plugins, fallback model and native agent selection; initialize for agents, skills, schemas and suggestions.");
        } else if (config instanceof CodexTerminalConfig) {
            hint(claudeSettings, "Codex CLI model, effort, sandbox and approvals are on General and become command line flags. "
                    + "The conversation is typed in the Terminal tab and copied into UCAI as Codex writes it.");
        } else if (config instanceof QwenConfig) {
            hint(claudeSettings, "Qwen settings are on General. The conversation is stored in UCAI and sent with each request; "
                    + "System prompt modes Append and Replace both send the selected prompt as the system message.");
        } else if (config instanceof AnthropicConfig) {
            hint(claudeSettings, "Claude API settings are on General. The conversation is stored in UCAI and sent with each request, "
                    + "thinking blocks included as the API requires; System prompt modes Append and Replace both send the selected prompt as the system prompt.");
        } else {
            hint(claudeSettings, "Codex model, effort, sandbox and approval settings are on General. Web search and shell restrictions are on Built-in tools. "
                    + "Codex uses its selected home for remaining native configuration.");
        }
        claudeSettings.layout(true, true);
    }

    private static String json(Object value) {
        try { return new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(value); }
        catch (Exception error) { throw new IllegalArgumentException("Cannot display native settings.", error); }
    }

    private static <T> T parse(Text editor, Class<T> type) {
        try { return new ObjectMapper().readValue(editor.getText().isBlank() ? "null" : editor.getText(), type); }
        catch (Exception error) { throw new IllegalArgumentException("Invalid JSON settings: " + error.getMessage(), error); }
    }

    private static List<String> parseList(Text editor) {
        try {
            var value = new ObjectMapper().readTree(editor.getText().isBlank() ? "null" : editor.getText());
            if (value == null || value.isNull()) return null;
            if (!value.isArray()) throw new IllegalArgumentException("Expected a JSON array or null.");
            List<String> result = new ArrayList<>();
            for (var item : value) {
                if (!item.isTextual()) throw new IllegalArgumentException("Tool and setting-source lists contain strings.");
                result.add(item.textValue());
            }
            return result;
        } catch (Exception error) { throw new IllegalArgumentException("Invalid list: " + error.getMessage(), error); }
    }

    private static void label(Composite parent, String text) {
        Label label = new Label(parent, SWT.WRAP);
        label.setText(text);
        label.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, false, false));
    }

    private static void hint(Composite parent, String text) {
        Label label = new Label(parent, SWT.WRAP);
        label.setText(text);
        GridData data = new GridData(SWT.FILL, SWT.TOP, true, false);
        data.horizontalSpan = 2;
        label.setLayoutData(data);
    }

    private static Text text(Composite parent, String title, String value, boolean multiline) {
        label(parent, title);
        Text text = new Text(parent, SWT.BORDER | (multiline ? SWT.MULTI | SWT.WRAP | SWT.V_SCROLL : SWT.SINGLE));
        text.setText(value == null ? "" : value);
        GridData data = new GridData(SWT.FILL, multiline ? SWT.FILL : SWT.CENTER, true, multiline);
        if (multiline) data.heightHint = 110;
        text.setLayoutData(data);
        return text;
    }

    private static Combo combo(Composite parent, String title, List<String> values, String selected) {
        label(parent, title);
        Combo combo = new Combo(parent, SWT.DROP_DOWN | SWT.READ_ONLY);
        List<String> choices = new ArrayList<>(values);
        if (!choices.contains(selected)) choices.add(selected);
        for (String value : choices) combo.add(value.isEmpty() ? "(Default / none)" : value);
        combo.setData(choices);
        combo.select(choices.indexOf(selected));
        combo.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        return combo;
    }

    @SuppressWarnings("unchecked")
    private static String choice(Combo combo) {
        List<String> values = (List<String>) combo.getData();
        return values.get(combo.getSelectionIndex());
    }

    private static List<String> names(Map<String, String> map) {
        List<String> result = new ArrayList<>();
        result.add("");
        result.addAll(map.keySet());
        return result;
    }

    private static Button button(Composite parent, String title, final Runnable action) {
        Button button = new Button(parent, SWT.PUSH);
        button.setText(title);
        button.addListener(SWT.Selection, new Listener() {
            @Override public void handleEvent(Event event) { action.run(); }
        });
        return button;
    }

    private void browseDirectory() {
        DirectoryDialog dialog = new DirectoryDialog(shell);
        dialog.setFilterPath(directory.getText());
        String path = dialog.open();
        if (path != null) directory.setText(path);
    }

    private void addMcpDirectory() {
        DirectoryDialog dialog = new DirectoryDialog(shell);
        String path = dialog.open();
        if (path != null) mcpDirectories.append((mcpDirectories.getText().isEmpty() ? "" : "\n") + path);
    }

    public SessionConfig readConfig() throws Exception {
        SessionConfig result = capture();
        result.validate();
        return result;
    }

    private SessionConfig capture() {
        SessionConfig result = new ObjectMapper().convertValue(original, type.configClass);
        result.model = chosenModel();
        result.disableShellTools = disableShellTools.getSelection();
        if (result instanceof CodexConfig config) {
            // Never save a pair the selected model rules out; it would be rejected on the next turn.
            result.effort = AgentModels.supports(modelChoices, result.model, choice(effort)) ? choice(effort) : "";
            config.sandbox = choice(sandbox);
            config.approvalPolicy = choice(approval);
            config.webSearch = choice(webSearch);
        } else if (result instanceof CodexTerminalConfig config) {
            result.effort = AgentModels.supports(modelChoices, result.model, choice(effort)) ? choice(effort) : "";
            config.sandbox = choice(sandbox);
            config.approvalPolicy = choice(approval);
        } else if (result instanceof QwenConfig config) {
            result.effort = choice(effort);
            config.enableThinking = enableThinking.getSelection();
            config.thinkingBudget = number(thinkingBudget, "Thinking budget");
            // Exclusive pair: an explicit effort retires the budget rather than failing validation.
            if (!result.effort.isEmpty()) config.thinkingBudget = 0;
            config.maxTokens = number(maxTokens, "Max output tokens");
            config.maxToolRounds = number(maxToolRounds, "Max model rounds per turn");
            config.contextWindow = number(contextWindow, "Context window tokens");
            config.parallelToolCalls = parallelToolCalls.getSelection();
            try { config.temperature = temperature.getText().isBlank() ? null : Double.valueOf(temperature.getText().trim()); }
            catch (NumberFormatException error) { throw new IllegalArgumentException("Temperature must be a number or blank."); }
            config.baseUrl = baseUrl.getText().isBlank() ? null : baseUrl.getText().trim();
        } else if (result instanceof AnthropicConfig config) {
            result.effort = AgentModels.supports(modelChoices, result.model, choice(effort)) ? choice(effort) : "";
            config.thinkingMode = choice(thinkingMode);
            config.thinkingDisplay = choice(thinkingDisplay);
            config.thinkingBudget = number(thinkingBudget, "Thinking budget");
            config.maxTokens = number(maxTokens, "Max output tokens");
            config.maxToolRounds = number(maxToolRounds, "Max model rounds per turn");
            config.contextWindow = number(contextWindow, "Context window tokens");
            config.parallelToolCalls = parallelToolCalls.getSelection();
            config.promptCaching = promptCaching.getSelection();
            try { config.temperature = temperature.getText().isBlank() ? null : Double.valueOf(temperature.getText().trim()); }
            catch (NumberFormatException error) { throw new IllegalArgumentException("Temperature must be a number or blank."); }
            config.baseUrl = baseUrl.getText().isBlank() ? null : baseUrl.getText().trim();
            config.betaHeaders = new ArrayList<>();
            for (String line : betaHeaders.getText().split("[\\s,]+"))
                if (!line.isBlank() && !config.betaHeaders.contains(line.trim())) config.betaHeaders.add(line.trim());
        } else {
            result.effort = AgentModels.supports(modelChoices, result.model, choice(effort)) ? choice(effort) : "";
            ClaudeConfig config = (ClaudeConfig) result;
            config.permissionMode = choice(permissionMode);
            config.debug = debug.getSelection();
            config.channelEnabled = channelEnabled.getSelection();
            config.strictMcpConfig = strictMcpConfig.getSelection();
            config.autoApproveSelectedTools = autoApproveSelectedTools.getSelection();
            config.allowedTools = parseList(allowedTools);
            config.disallowedTools = parseList(disallowedTools);
            config.settingSources = parseList(settingSources);
            config.settings = parse(inlineSettings, com.fasterxml.jackson.databind.node.ObjectNode.class);
            config.mcpServers = parse(externalMcp, com.fasterxml.jackson.databind.node.ObjectNode.class);
            config.nativeOptions = parse(nativeOptionsJson, com.sodol.ucai.claude.ClaudeNativeOptions.class);
            config.additionalDirectories = nativeDirectories.getText().lines().filter(line -> !line.isBlank()).map(String::trim).toList();
            config.tools = switch (builtinMode.getSelectionIndex()) {
                case 0 -> null;
                case 1 -> builtinSelector.getSelected();
                default -> new ArrayList<>();
            };
            config.nativeReadImages = nativeReadImages.getSelection();
            config.nativeReadPatterns = new ArrayList<>();
            for (String line : nativeReadPatterns.getText().split("\\R"))
                if (!line.isBlank() && !config.nativeReadPatterns.contains(line.trim())) config.nativeReadPatterns.add(line.trim());
        }
        result.systemPromptMode = choice(promptMode);
        if (type.isApi()) {
            // An API agent has no native home and runs its tools in process.
            result.agentHome = null;
            result.mcpPort = 0;
        } else {
            result.agentHome = switch (homeMode.getSelectionIndex()) {
                case 0 -> null;
                case 1 -> "";
                default -> homeDirectory.getText().trim();
            };
            if (homeMode.getSelectionIndex() == 2 && result.agentHome.isBlank()) throw new IllegalArgumentException("Choose the custom agent home directory.");
            result.mcpPort = Integer.parseInt(mcpPort.getText().trim());
        }
        result.autoApproveMcpTools = autoApproveMcpTools.getSelection();
        result.instructions = instructions.getText();
        result.systemPromptName = choice(systemName);
        result.systemPrompt = systemBody.getText();
        result.initialPromptName = choice(initialName);
        result.initialPrompt = initialBody.getText();
        result.mcpEnabled = mcpTools.getSelectionIndex() != 0;
        if (result.mcpEnabled) result.developmentTools = mcpTools.getSelectionIndex() == 2;
        result.mcpDesktopTools = mcpDesktopTools.getSelection();
        result.mcpDirectories.clear();
        for (String line : mcpDirectories.getText().split("\\R")) {
            if (!line.isBlank()) {
                String path = com.sodol.ucai.project.Project.normalizeDirectory(line);
                if (!result.mcpDirectories.contains(path)) result.mcpDirectories.add(path);
            }
        }
        return result;
    }

    public AgentType agentType() { return type; }

    private static int number(Text text, String name) {
        try { return Integer.parseInt(text.getText().trim()); }
        catch (NumberFormatException error) { throw new IllegalArgumentException(name + " must be a whole number."); }
    }

    private void agentOptions(SessionConfig config) {
        for (Control control : nativeOptions.getChildren()) control.dispose();
        effort = null; // Each branch rebuilds its own effort control.
        switch (config) {
            case CodexConfig codex -> {
                effort = combo(nativeOptions, "Reasoning effort", AgentModels.efforts(type, modelChoices, chosenModel()), config.effort);
                sandbox = combo(nativeOptions, "Sandbox", List.of("read-only", "workspace-write", "danger-full-access"), codex.sandbox);
                approval = combo(nativeOptions, "Approvals", List.of("on-request", "untrusted", "never"), codex.approvalPolicy);
            }
            case CodexTerminalConfig terminal -> {
                effort = combo(nativeOptions, "Reasoning effort", AgentModels.efforts(type, modelChoices, chosenModel()), config.effort);
                sandbox = combo(nativeOptions, "Sandbox", List.of("read-only", "workspace-write", "danger-full-access"), terminal.sandbox);
                approval = combo(nativeOptions, "Approvals", List.of("on-request", "untrusted", "never"), terminal.approvalPolicy);
                hint(nativeOptions, "These become command line flags when the terminal launches Codex, so a change applies to the next launch.");
            }
            case ClaudeConfig claude -> {
                effort = combo(nativeOptions, "Effort", AgentModels.efforts(type, modelChoices, chosenModel()), config.effort);
                permissionMode = combo(nativeOptions, "Permissions",
                        List.of("", "default", "acceptEdits", "plan", "dontAsk", "bypassPermissions", "auto"), claude.permissionMode);
            }
            case QwenConfig qwen -> {
                enableThinking = check(nativeOptions, "Enable thinking (reasoning is shown in the transcript)", qwen.enableThinking);
                effort = combo(nativeOptions, "Reasoning effort", AgentModels.efforts(type, modelChoices, chosenModel()), config.effort);
                hint(nativeOptions, "Qwen accepts a reasoning effort or a thinking budget, not both; an effort clears the budget.");
                thinkingBudget = text(nativeOptions, "Thinking budget (0 = model default)", Integer.toString(qwen.thinkingBudget), false);
                maxTokens = text(nativeOptions, "Max output tokens (0 = model maximum)", Integer.toString(qwen.maxTokens), false);
                temperature = text(nativeOptions, "Temperature (blank = model default)", qwen.temperature == null ? "" : qwen.temperature.toString(), false);
                maxToolRounds = text(nativeOptions, "Max model rounds per turn", Integer.toString(qwen.maxToolRounds), false);
                contextWindow = text(nativeOptions, "Context window tokens (0 = unknown)", Integer.toString(qwen.contextWindow), false);
                parallelToolCalls = check(nativeOptions, "Allow parallel tool calls", qwen.parallelToolCalls);
                baseUrl = text(nativeOptions, "Base URL (blank = Options > UCAI)", qwen.baseUrl, false);
                hint(nativeOptions, "Blank model uses " + QwenConfig.DEFAULT_MODEL + ". The API key is read from "
                        + com.sodol.ucai.qwen.QwenSettings.KEY_FILE + " in the cloud storage directory when a message is sent.");
            }
            case AnthropicConfig anthropic -> {
                effort = combo(nativeOptions, "Effort", AgentModels.efforts(type, modelChoices, chosenModel()), config.effort);
                thinkingMode = combo(nativeOptions, "Thinking", AnthropicConfig.THINKING_MODES, anthropic.thinkingMode);
                thinkingDisplay = combo(nativeOptions, "Thinking display", AnthropicConfig.THINKING_DISPLAYS, anthropic.thinkingDisplay);
                hint(nativeOptions, "Default thinking is adaptive on current models, steered by effort; enabled is the fixed budget that models from 4.7 on reject. "
                        + "Summarized display shows the reasoning in the transcript; the API's own default hides it.");
                thinkingBudget = text(nativeOptions, "Thinking budget (enabled mode only)", Integer.toString(anthropic.thinkingBudget), false);
                maxTokens = text(nativeOptions, "Max output tokens (0 = model maximum)", Integer.toString(anthropic.maxTokens), false);
                temperature = text(nativeOptions, "Temperature (blank = model default)", anthropic.temperature == null ? "" : anthropic.temperature.toString(), false);
                maxToolRounds = text(nativeOptions, "Max model rounds per turn", Integer.toString(anthropic.maxToolRounds), false);
                contextWindow = text(nativeOptions, "Context window tokens (0 = unknown)", Integer.toString(anthropic.contextWindow), false);
                parallelToolCalls = check(nativeOptions, "Allow parallel tool calls", anthropic.parallelToolCalls);
                promptCaching = check(nativeOptions, "Prompt caching (system prompt and latest message as cache breakpoints)", anthropic.promptCaching);
                baseUrl = text(nativeOptions, "Base URL (blank = Options > UCAI)", anthropic.baseUrl, false);
                betaHeaders = text(nativeOptions, "Beta headers (one per line)", String.join("\n", anthropic.betaHeaders), true);
                hint(nativeOptions, "Blank model uses " + AnthropicConfig.DEFAULT_MODEL + ". The API key is read from "
                        + com.sodol.ucai.anthropic.AnthropicSettings.KEY_FILE + " in the cloud storage directory when a message is sent.");
            }
            default -> throw new IllegalArgumentException("Unsupported session configuration.");
        }
        nativeOptions.layout(true, true);
    }

    /** Settings with no meaning for the selected agent are shown disabled. */
    private void updateAgentControls() {
        boolean api = type.isApi();
        homeMode.setEnabled(!api);
        homeDirectory.setEnabled(!api);
        mcpPort.setEnabled(!api);
        updateEffortChoices();
    }

    private static Button check(Composite parent, String text, boolean selected) {
        Button button = new Button(parent, SWT.CHECK);
        button.setText(text);
        button.setSelection(selected);
        GridData layout = new GridData(SWT.FILL, SWT.CENTER, true, false);
        layout.horizontalSpan = 2;
        button.setLayoutData(layout);
        return button;
    }

    private void toolOptions(SessionConfig config) {
        for (Control control : toolsTab.getChildren()) control.dispose();
        disableShellTools = check(toolsTab, "Disable built-in shell tools", config.disableShellTools);
        if (config instanceof ClaudeConfig claude) {
            builtinMode = combo(toolsTab, "Claude built-in tools", List.of("CLI defaults", "Selected tools", "None"),
                    claude.tools == null ? "CLI defaults" : claude.tools.isEmpty() ? "None" : "Selected tools");
            hint(toolsTab, "Shell tools remain excluded while Disable built-in shell tools is checked, including in CLI defaults and Selected tools modes.");
            hint(toolsTab, "None removes all Claude built-in tools. MCP tools remain available according to the MCP tab.");
            builtinSelector = new BuiltinToolsSelector(toolsTab, SWT.NONE, claude.tools);
            GridData layout = new GridData(SWT.FILL, SWT.TOP, true, false);
            layout.horizontalSpan = 2;
            builtinSelector.setLayoutData(layout);
            updateBuiltinSelection();
            builtinMode.addListener(SWT.Selection, new Listener() {
                @Override public void handleEvent(Event event) { updateBuiltinSelection(); }
            });
            hint(toolsTab, "Unchecked tools are omitted in Selected tools mode. An empty selection stays empty when saved or reopened.");
            nativeReadImages = check(toolsTab, "Allow native Read for images (PNG, JPEG, GIF, WebP)", claude.nativeReadImages);
            nativeReadPatterns = text(toolsTab, "Image patterns\n(one absolute glob per line)", String.join("\n", claude.nativeReadPatterns), true);
            addReadDirectory = button(toolsTab, "Add directory...", this::addReadDirectory);
            hint(toolsTab, "When checked, Claude's own Read tool is added and allowed only for files matching these patterns, so Claude sees them as images. "
                    + "Other native reads are refused and routed to the MCP read_file tool. ** matches across directories; {png,jpg} lists alternatives.");
            hint(toolsTab, "If Read is already available (CLI defaults, or checked above), it stays unrestricted and the patterns are not applied.");
            nativeReadImages.addListener(SWT.Selection, new Listener() {
                @Override public void handleEvent(Event event) { updateNativeRead(); }
            });
            updateNativeRead();
        } else if (config instanceof QwenConfig || config instanceof AnthropicConfig) {
            disableShellTools.setEnabled(false);
            String agent = config instanceof QwenConfig ? "Qwen" : "The Claude API";
            hint(toolsTab, agent + " has no built-in tools. UCAI runs the tools selected on the MCP tab itself; the model only requests them.");
            hint(toolsTab, "Without tool pre-approval, each tool call opens a dialog. A tool call is saved before it runs and is never run again automatically.");
        } else if (config instanceof CodexTerminalConfig) {
            // No web search control: the terminal agent passes no such flag on the command line.
            hint(toolsTab, "The shell setting removes Codex's native shell tools from the command line. Sandbox governs native file writes.");
        } else {
            CodexConfig codex = (CodexConfig) config;
            webSearch = combo(toolsTab, "Built-in web search", List.of("", "disabled", "cached", "live"), codex.webSearch);
            hint(toolsTab, "HR defaults: read-only sandbox and disabled shell tools. Use MCP Development mode for file changes.");
            hint(toolsTab, "The shell setting removes native shell tools. The Sandbox setting controls native file writes; saved sessions keep their selected sandbox.");
        }
        hint(toolsTab, "Changes apply on the next connection, including when resuming this conversation.");
        toolsTab.layout(true, true);
    }

    private void updateBuiltinSelection() {
        boolean selected = builtinMode.getSelectionIndex() == 1;
        for (Control control : builtinSelector.getChildren()) control.setEnabled(selected);
    }

    private void updateNativeRead() {
        boolean enabled = nativeReadImages.getSelection();
        nativeReadPatterns.setEnabled(enabled);
        addReadDirectory.setEnabled(enabled);
    }

    private void addReadDirectory() {
        DirectoryDialog dialog = new DirectoryDialog(shell);
        String path = dialog.open();
        if (path == null) return;
        String pattern = com.sodol.ucai.claude.NativeReadGate.patternFor(java.nio.file.Path.of(path));
        nativeReadPatterns.append((nativeReadPatterns.getText().isBlank() ? "" : "\n") + pattern);
    }

    private void switchAgent(AgentType selected) {
        if (selected == type) return;
        try { configs.put(type, capture()); }
        catch (RuntimeException error) {
            for (Map.Entry<AgentType, Button> radio : radios.entrySet()) radio.getValue().setSelection(radio.getKey() == type);
            failed(error.getMessage());
            return;
        }
        String previousName = type.label;
        type = selected;
        selectedAgent = type.id;
        saveCfg();
        original = configs.get(type);
        if (name.getText().equals(previousName)) name.setText(type.label);
        modelChoices = seeded(type);
        fillModels(original.model);
        instructions.setText(original.instructions);
        agentOptions(original);
        select(systemName, names(systems), original.systemPromptName);
        systemBody.setText(original.systemPrompt);
        select(promptMode, List.of("none", "append", "replace"), original.systemPromptMode);
        homeMode.select(original.agentHome == null ? 0 : original.agentHome.isEmpty() ? 1 : 2);
        homeDirectory.setText(original.agentHome == null ? "" : original.agentHome);
        autoApproveMcpTools.setSelection(original.autoApproveMcpTools);
        mcpPort.setText(Integer.toString(original.mcpPort));
        select(initialName, names(original.initialPrompts), original.initialPromptName);
        initialBody.setText(original.initialPrompt);
        mcpTools.select(!original.mcpEnabled ? 0 : original.developmentTools ? 2 : 1);
        mcpDesktopTools.setSelection(original.mcpDesktopTools);
        toolOptions(original);
        nativeSettings(original);
        updateAgentControls();
        refreshScrolls();
        mcpDirectories.setText(String.join("\n", original.mcpDirectories));
        shell.layout(true, true);
    }

    private static void select(Combo combo, List<String> values, String value) {
        List<String> choices = new ArrayList<>(values);
        if (!choices.contains(value)) choices.add(value);
        combo.removeAll();
        for (String choice : choices) combo.add(choice.isEmpty() ? "(Default / none)" : choice);
        combo.setData(choices);
        combo.select(choices.indexOf(value));
    }

    private void save() {
        try {
            if (name.getText().isBlank()) throw new IllegalArgumentException("Enter a session name.");
            if (directory.getText().isBlank()) throw new IllegalArgumentException("Choose a working directory.");
            readConfig();
            save.save(this);
        } catch (Exception error) { failed(error.getMessage()); }
    }

    public String name() { return name.getText().trim(); }
    public String directory() { return directory.getText().trim(); }
    public Shell getShell() { return shell; }
    public boolean isDisposed() { return shell.isDisposed(); }
    public boolean isBusy() { return busy; }
    public void open() { shell.open(); name.setFocus(); }
    public void saved() { if (!shell.isDisposed()) shell.dispose(); }
    public void setBusy(boolean value) {
        if (shell.isDisposed()) return;
        busy = value;
        tabs.setEnabled(!value);
        ok.setEnabled(!value);
        cancel.setEnabled(!value);
    }
    public void failed(String message) {
        setBusy(false);
        MessageBox error = new MessageBox(shell, SWT.ICON_ERROR | SWT.OK);
        error.setText("Session Settings");
        error.setMessage(message == null ? "Could not save session settings." : message);
        error.open();
    }
}
