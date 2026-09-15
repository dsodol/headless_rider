package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Wraps a Claude Code CLI session.
 *
 * Each call to {@link #send} spawns a short-lived {@code claude --print} process.
 * The session ID is provided at construction and passed via {@code --session-id}
 * on the first invocation, then {@code --resume} for subsequent messages.
 *
 * The process streams NDJSON to stdout. A reader thread parses each line and
 * dispatches to callbacks. All callbacks fire on the reader thread — the caller
 * is responsible for thread-safety (e.g. {@code Display.asyncExec}).
 *
 * All NDJSON lines are appended to a session file for persistence and replay.
 *
 * See
 * https://code.claude.com/docs/en/headless
 * https://code.claude.com/docs/en/cli-reference
 */
// Legacy HR per-message runner. New programmatic integrations use ClaudeCodeClient.
public class ClaudeCodeSession {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private static final ObjectMapper mapper = new ObjectMapper();

    private final Path workingDirectory;
    private final String sessionId;
    private final Path sessionFile;
    private final List<JsonNode> messageHistory = new ArrayList<>();
    private final List<String> rawLines = new ArrayList<>();

    // Current execution state
    private Process currentProcess;
    private Thread readerThread;
    private volatile boolean busy;
    private boolean firstSend;

    /** When true, append the system prompt to CC's default instead of replacing it. */
    private boolean appendSystemPrompt;

    /** Extra environment variables for the spawned process (e.g. CLAUDE_CONFIG_DIR), or null. */
    private Map<String, String> envOverride;

    /**
     * Callbacks for a single execution. All fire on the reader thread.
     */
    public interface Callbacks {
        /** Raw NDJSON line from stdout (for Raw tab). */
        void onRawLine(String line);

        /** Streaming text delta token. */
        void onStreamDelta(String text);

        /** Complete assistant message (text + tool_use blocks). */
        void onAssistantMessage(JsonNode message);

        /** Tool use block from assistant message. */
        void onToolUse(String toolName, JsonNode input, String toolUseId);

        /** Tool result message (top-level only, not agent-internal). */
        void onToolResult(JsonNode message);

        /** Session ID extracted from system init message. */
        void onSessionId(String sessionId);

        /** Agent task started. */
        void onTaskStarted(String taskId, String description, String toolUseId);

        /** Agent task progress. */
        void onTaskProgress(String taskId, String description, String lastToolName);

        /** Agent task completed. */
        void onTaskCompleted(String taskId, String summary);

        /** Result message — execution complete. Contains cost, usage, etc. */
        void onResult(JsonNode result);

        /** Process finished (EOF on stdout). */
        void onDone();

        /** Error during execution. */
        void onError(String error);
    }

    /**
     * @param workingDirectory Claude Code working directory
     * @param sessionId        UUID for this session (used as --session-id / --resume)
     * @param resume           true if session was previously used (use --resume from start)
     * @param sessionFile      NDJSON file to append conversation lines to
     */
    public ClaudeCodeSession(Path workingDirectory, String sessionId, boolean resume, Path sessionFile) {
        this.workingDirectory = workingDirectory;
        this.sessionId = sessionId;
        this.firstSend = !resume;
        this.sessionFile = sessionFile;
    }

    public Path getWorkingDirectory() {
        return workingDirectory;
    }

    public String getSessionId() {
        return sessionId;
    }

    public List<JsonNode> getMessageHistory() {
        return messageHistory;
    }

    public List<String> getRawLines() {
        return rawLines;
    }

    public boolean isBusy() {
        return busy;
    }

    public void setAppendSystemPrompt(boolean appendSystemPrompt) {
        this.appendSystemPrompt = appendSystemPrompt;
    }

    /** Extra environment variables applied to each spawned process, or null for none. */
    public void setEnvOverride(Map<String, String> envOverride) {
        this.envOverride = envOverride;
    }

    /**
     * Send a message. Spawns a claude process, reads streaming response.
     *
     * @param prompt   the user message
     * @param model    model alias: "opus", "sonnet", "haiku"; "default" (or null/empty) omits --model
     * @param permissionMode one of "default", "acceptEdits", "plan", "bypassPermissions"; null/"default" omits the flag
     * @param debug    true to pass the CLI's --debug flag (CC writes its own debug log)
     * @param toolsEnabled true for full tools, false for chat-only
     * @param mcpConfigPath path to MCP config JSON (used when toolsEnabled), or null
     * @param systemPrompt system prompt text, or null/empty for no system prompt
     * @param callbacks callbacks for streaming events
     */
    public void send(String prompt, String model, String permissionMode, boolean debug, boolean toolsEnabled, String mcpConfigPath, String systemPrompt, Callbacks callbacks) {
        send(prompt, model, permissionMode, debug, toolsEnabled, mcpConfigPath, systemPrompt, false, callbacks);
    }

    public void send(String prompt, String model, String permissionMode, boolean debug, boolean toolsEnabled, String mcpConfigPath, String systemPrompt, boolean skipUserLine, Callbacks callbacks) {
        if (busy) {
            callbacks.onError("Session is busy");
            return;
        }

        busy = true;

        // Append user prompt to session file (unless caller already wrote it)
        if (!skipUserLine) {
            appendToSessionFile("{\"role\":\"user\",\"text\":" + escapeJson(prompt) + "}");
        }

        List<String> command = buildCommand(model, permissionMode, debug, toolsEnabled, mcpConfigPath, systemPrompt);
        log.info("Executing: {}", String.join(" ", command));

        // Emit the command as a synthetic raw line (for Raw tab and session file)
        try {
            String cmdJson = "{\"type\":\"command\",\"command\":" + mapper.writeValueAsString(command) + "}";
            rawLines.add(cmdJson);
            appendToSessionFile(cmdJson);
            callbacks.onRawLine(cmdJson);
        } catch (Exception e) {
            log.error("Failed to serialize command", e);
        }

        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(workingDirectory.toFile());
            pb.redirectErrorStream(true);
            if (envOverride != null && !envOverride.isEmpty()) {
                pb.environment().putAll(envOverride);
                log.debug("Env override applied: {}", envOverride.keySet());
            }
            currentProcess = pb.start();

            // Write prompt to stdin (avoids command-line length limits and encoding issues)
            OutputStream stdin = currentProcess.getOutputStream();
            stdin.write(prompt.getBytes(StandardCharsets.UTF_8));
            stdin.close();

            firstSend = false;

            readerThread = new Thread(() -> readProcessOutput(currentProcess, callbacks), "cc-reader-" + hashCode());
            readerThread.setDaemon(true);
            readerThread.start();

        } catch (Exception e) {
            log.error("Failed to start claude process", e);
            busy = false;
            currentProcess = null;
            callbacks.onError("Failed to start: " + e.getMessage());
        }
    }

    /**
     * Cancel the current execution by killing the process.
     */
    public void cancel() {
        if (currentProcess != null && currentProcess.isAlive()) {
            log.info("Cancelling execution");
            currentProcess.descendants().forEach(ProcessHandle::destroyForcibly);
            currentProcess.destroyForcibly();
        }
    }

    private List<String> buildCommand(String model, String permissionMode, boolean debug, boolean toolsEnabled, String mcpConfigPath, String systemPrompt) {
        List<String> cmd = new ArrayList<>();
        cmd.add("claude");
        cmd.add("--print");
        cmd.add("--output-format");
        cmd.add("stream-json");
        cmd.add("--verbose");
        cmd.add("--include-partial-messages");
        cmd.add("--strict-mcp-config");

        if (debug) {
            cmd.add("--debug");
        }

        if (model != null && !model.isEmpty() && !"default".equals(model)) {
            cmd.add("--model");
            cmd.add(model);
        }

        if (permissionMode != null && !permissionMode.isEmpty() && !"default".equals(permissionMode)) {
            cmd.add("--permission-mode");
            cmd.add(permissionMode);
        }

        if (firstSend) {
            cmd.add("--session-id");
            cmd.add(sessionId);
        } else {
            cmd.add("--resume");
            cmd.add(sessionId);
        }

        if (toolsEnabled) {
            if (mcpConfigPath != null && !mcpConfigPath.isEmpty()) {
                cmd.add("--mcp-config");
                cmd.add(mcpConfigPath);
            }
            cmd.add("--tools");
            cmd.add("Read,Edit,WebFetch,WebSearch");
            cmd.add("--allowed-tools");
            cmd.add("Read Edit WebFetch WebSearch mcp__hr-mcp__*");
        } else {
            cmd.add("--tools");
            cmd.add("Read,Edit,WebFetch,WebSearch");
            cmd.add("--allowed-tools");
            cmd.add("Read Edit WebFetch WebSearch");
        }

        if (systemPrompt != null && !systemPrompt.trim().isEmpty()) {
            Path promptFile = sessionFile.resolveSibling(sessionFile.getFileName() + "_sysprompt.txt");
            if (!Files.exists(promptFile)) {
                try {
                    Files.writeString(promptFile, systemPrompt.trim(), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    log.error("Failed to write system prompt file: {}", promptFile, e);
                }
            }
            cmd.add(appendSystemPrompt ? "--append-system-prompt-file" : "--system-prompt-file");
            cmd.add(promptFile.toString());
        }

        cmd.add("--permission-prompt-tool");
        cmd.add("mcp__hr-mcp__permission_prompt");

        // Prompt is piped via stdin, not passed as CLI arg
        return cmd;
    }

    private void readProcessOutput(Process process, Callbacks callbacks) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {

            String line;
            while ((line = reader.readLine()) != null) {
                log.debug("CC stdout: {}", line);

                if (line.isBlank()) continue;

                rawLines.add(line);
                appendToSessionFile(line);
                callbacks.onRawLine(line);

                try {
                    JsonNode node = mapper.readTree(line);
                    dispatch(node, callbacks);
                } catch (Exception e) {
                    log.warn("Failed to parse NDJSON line: {}", line, e);
                }
            }

            // Wait for process to exit
            int exitCode = process.waitFor();
            log.info("Claude process exited with code {}", exitCode);

        } catch (Exception e) {
            if (busy) {
                log.error("Error reading claude process output", e);
                callbacks.onError("Read error: " + e.getMessage());
            }
        } finally {
            busy = false;
            currentProcess = null;
            readerThread = null;
            callbacks.onDone();
        }
    }

    private void dispatch(JsonNode node, Callbacks callbacks) {
        String type = node.path("type").asText("");
        log.debug("Dispatch type={}", type);

        switch (type) {
            case "system" -> {
                String subtype = node.path("subtype").asText("");
                switch (subtype) {
                    case "init" -> {
                        String sid = node.path("session_id").asText(null);
                        if (sid != null) {
                            callbacks.onSessionId(sid);
                            log.info("Session ID confirmed: {}", sid);
                        }
                    }
                    case "task_started" -> callbacks.onTaskStarted(
                            node.path("task_id").asText(""),
                            node.path("description").asText(""),
                            node.path("tool_use_id").asText(""));
                    case "task_progress" -> callbacks.onTaskProgress(
                            node.path("task_id").asText(""),
                            node.path("description").asText(""),
                            node.path("last_tool_name").asText(""));
                    case "task_notification" -> callbacks.onTaskCompleted(
                            node.path("task_id").asText(""),
                            node.path("summary").asText(""));
                }
            }

            case "stream_event" -> {
                JsonNode event = node.path("event");
                if ("content_block_delta".equals(event.path("type").asText())) {
                    JsonNode delta = event.path("delta");
                    if ("text_delta".equals(delta.path("type").asText())) {
                        String text = delta.path("text").asText("");
                        if (!text.isEmpty()) {
                            callbacks.onStreamDelta(text);
                        }
                    }
                }
            }

            case "assistant" -> {
                messageHistory.add(node);

                // Extract tool_use blocks from content array
                JsonNode content = node.path("message").path("content");
                if (content.isArray()) {
                    for (JsonNode block : content) {
                        if ("tool_use".equals(block.path("type").asText())) {
                            callbacks.onToolUse(
                                    block.path("name").asText(""),
                                    block.path("input"),
                                    block.path("id").asText(""));
                        }
                    }
                }

                callbacks.onAssistantMessage(node);
            }

            case "user" -> {
                messageHistory.add(node);
                // Only dispatch top-level tool results (not agent-internal)
                String parentToolUseId = node.path("parent_tool_use_id").asText(null);
                if (parentToolUseId == null || node.path("parent_tool_use_id").isNull()) {
                    callbacks.onToolResult(node);
                }
            }

            case "result" -> {
                messageHistory.add(node);
                callbacks.onResult(node);
            }
        }
    }

    void appendToSessionFile(String line) {
        try {
            Files.writeString(sessionFile, line + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            log.error("Failed to append to session file: {}", sessionFile, e);
        }
    }

    private static String escapeJson(String s) {
        try {
            return mapper.writeValueAsString(s);
        } catch (Exception e) {
            log.error("Failed to escape JSON string", e);
            return "\"\"";
        }
    }
}
