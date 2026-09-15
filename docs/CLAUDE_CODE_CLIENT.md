# Shared Claude Code client

`ClaudeCodeClient` and `ClaudeCodeOptions` live in
`com.sodol.japp.subapps.headless_rider`. They contain no SWT or application/database
dependencies. HR and UCAI compile the same source.

This is the new programmatic client. HR's existing `ClaudeCodeSession` remains the
compatibility runner for `HeadlessRiderFrame`; the terminal-based CC UI is separate.
The new client owns a persistent native Claude process and uses the bidirectional
Agent SDK protocol. It supports multiple turns without restarting the process.

## Compatibility baseline

Reviewed on 2026-09-15 against:

- Anthropic's [published TypeScript SDK 0.3.272 declarations](https://unpkg.com/@anthropic-ai/claude-agent-sdk@0.3.272/sdk.d.ts)
  and its [process implementation](https://unpkg.com/@anthropic-ai/claude-agent-sdk@0.3.272/sdk.mjs).
- Anthropic's [Python control implementation, pinned revision](https://github.com/anthropics/claude-agent-sdk-python/blob/e773e44608c4873f30c8ebf78d69410e2a8b0901/src/claude_agent_sdk/_internal/query.py).
- The [native CLI reference](https://code.claude.com/docs/en/cli-reference).

Native checks ran on Windows x64 / Java 25 / Claude Code **2.1.270**.
There is no Node/Python SDK runtime dependency; install the native `claude`
executable and use its existing authentication. An explicit executable command
can select a different native installation or a Node executable plus CLI script.
Batch files and `cmd.exe` launchers are rejected.

The client retains JSON fields instead of freezing the native schema into Java
enums. New options can use `option`/`flag`/`repeat`, new initialize fields can use
`initialize`, and new controls can use `request`/`handler`.
Availability still depends on the installed CLI, model, provider and account.
Unsupported controls fail explicitly. The Java client does not install or upgrade
Claude, emulate unavailable native features, or replace the SDK's cloud/browser
transports and offline transcript-file utilities.

## Minimal use

Run lifecycle ownership on an application worker; never wait on a future from SWT.

```java
ClaudeCodeOptions options = new ClaudeCodeOptions()
        .directory(projectDirectory)
        .partialMessages(true)
        .replayUserMessages(true);

ClaudeCodeClient client = new ClaudeCodeClient(options, new ClaudeCodeClient.Listener() {
    @Override public void onEvent(JsonNode event) throws Exception {
        // Persist the complete native envelope here, then notify the view.
        sessionEvents.append(event);
    }
    @Override public void onClosed(Throwable cause) {
        sessionState.disconnected(cause);
    }
});
try {
    JsonNode initialization = client.start().get(60, TimeUnit.SECONDS);
    JsonNode result = client.query("Explain this project.", Duration.ofMinutes(5))
            .get(6, TimeUnit.MINUTES);
    String nativeId = client.sessionId();
    // result also retains usage, modelUsage, cost, structured_output and errors.
} finally {
    client.close();
    client.termination().get(10, TimeUnit.SECONDS);
}
```

The `sessionEvents` and `sessionState` calls illustrate the owning application's
storage/lifecycle integration. The client itself does not choose a database.

`start()` is asynchronous and idempotent for this instance. Its future completes
after the native initialize response. Native MCP connections may become ready
later; inspect `mcpServerStatus()` when connection readiness matters.

`send(String)` or `send(ObjectNode)` acknowledges the pipe write, not completion of
the model's turn. `query` correlates result frames by the user-message UUID, which
also keeps unrelated background continuations from completing the wrong future.
A successful-looking result with `is_error=true` produces `ResultException`,
which retains the complete native result.

## Defaults and configuration

An omitted setting inherits Claude's native default. In particular the client does
not silently replace the system prompt, disable user/project settings, select a
model, restrict built-in tools, bypass permissions, or enforce strict MCP config.

Null removes an override. Empty lists/strings remain explicit where the native
option supports them: `tools(List.of())` disables built-in tools,
`settingSources(List.of())` excludes those settings files, and
`systemPrompt("")` supplies an empty custom prompt. Blank/default model selects
the configured default. `permissionMode("default")` explicitly selects native
standard permissions; null leaves the native choice alone.

| Feature | Java configuration |
| --- | --- |
| Primary working directory / additional roots | `directory`, `additionalDirectories`; null cwd inherits the host cwd |
| Native executable / environment | `executable(List<String>)`, `environment(key, value)`; null value removes the inherited variable |
| Model, fallback chain, effort, thinking | `model`, `fallbackModel`, `effort`, `thinking(mode, budget, display)` |
| Turn, cost and task budgets / betas | `maxTurns`, `maxBudgetUsd`, `taskBudget`, `betas` |
| Tool availability and permission rules | `tools`, `allowedTools`, `disallowedTools`; available tools and pre-approved tools are separate |
| Permission modes / bypass enablement / no prompt surface | `permissionMode`, `allowDangerouslySkipPermissions`, `permissionPrompts` |
| Inline settings / settings file / sources / sandbox | `settings`, `option("settings", path)`, `settingSources`, `sandbox` |
| Managed settings / AskUserQuestion configuration | `managedSettings`, `questionOptions(previewFormat, extendedQuestions, optionalDescriptions)` |
| New, resumed, continued, forked sessions | `sessionId`, `resume`, `continueConversation`, `forkSession` |
| Resume at a message / validate discarded turn | `resumeSessionAt`, `resumeDropsTurn` |
| Native persistence / file checkpoints / transcript mirror | `persistSession`, `fileCheckpointing`, `mirrorTranscript` |
| System prompt blocks, append, snapshot | `systemPrompt`, `systemPromptBlocks`, `appendSystemPrompt`, `systemPromptSnapshot` |
| Dynamic prompt sections / subagent prompt appendix | `initialize("excludeDynamicSections", ...)`, `initialize("appendSubagentSystemPrompt", ...)` |
| Named agent and definitions / aliases / plan instructions | `agent`, `agents`, `toolAliases`, `planModeInstructions` |
| Skill visibility | `skills`; null inherits discovery, empty hides skills; permission rules remain separate |
| Plugin directories / large stdin plugin list | `pluginDirectories`, `plugins`; stdin delivery adds `--await-initialize` and checks `plugins_applied` |
| External MCP / in-process MCP / strict discovery | `mcpServers`, `option("mcp-config", path)`, `sdkMcpServer`, `strictMcpConfig` |
| JSON-schema output | `jsonSchema`, sent through initialize |
| Streaming, replay, subagent text, hook events | `partialMessages`, `replayUserMessages`, `forwardSubagentText`, `hookEvents` |
| Suggestions / progress summaries / title | `promptSuggestions`, `agentProgressSummaries`, `title` |
| Per-task stop support / native dialogs | `perTaskStopAffordance`, `userDialogHandler` |
| Diagnostics / buffer and queue limits / control timeout | `option("debug-file", path)`, `flag("debug", true)`, `maxLineBytes`, `queueLimits`, `controlTimeout` |

Prompt bodies, agents, hooks, schema and large plugin lists travel through stdin.
Windows command-line length limits still apply to native CLI arguments; use
native configuration files for large settings/MCP configurations.

Java's default Windows ProcessBuilder mode loses unescaped embedded quotes.
The client encodes native argument tokens for that mode, including quotes,
spaces and backslashes, without changing the JVM-wide process policy or invoking
a shell. The safe ProcessBuilder mode and ordinary Unix argv are also supported.
Command arguments and environment values are not logged.

## Runtime control surface

Convenience methods cover the current process SDK controls:

- Model and permissions: `setModel`, `setPermissionMode`,
  `setMcpPermissionModeOverride`, `setMaxThinkingTokens`,
  `applyFlagSettings`, `updateSettings`, `getSettings`, `listPermissionRules`.
- Capabilities: `initializationResult`, `supportedCommands`,
  `supportedModels`, `supportedAgents`, `accountInfo`, `reinitialize`,
  `getBinaryVersion`, `listModels`, `getHooksListing`.
- Context and usage: `getContextUsage`, `getSessionCost`, `getUsage`
  (the native usage API is experimental).
- MCP: `mcpServerStatus`, `reconnectMcpServer`, `toggleMcpServer`,
  `setMcpServers`, `callMcpTool`. Native `mcp_call` accepts external
  servers; SDK-hosted tools are invoked by Claude over the registered bridge.
- Plugins and context sources: `reloadPlugins`, `reloadSkills`,
  `reloadOutputStyles`, `registerRepoRoot`.
- Files/checkpoints: `readFile`, `fileSuggestions`, `seedReadState`,
  `rewindFiles` including dry run.
- Tasks/session: `interrupt` including cancel-queued, `stopTask`,
  `backgroundTasks`, `cancelQueuedMessage`, `renameSession`, `setColor`.

Return values retain complete native response objects. Native permission and
setting rules still apply to controls that read or mutate files/settings.
Generic `request(subtype, fields, timeout)` exposes the complete wire surface,
including native options not covered by a convenience overload.

## Permissions, hooks, MCP and dialogs

Handlers receive the original request fields, its correlation ID, and a
cancellation signal. They run on separate workers and may return an incomplete
future while an application UI/HTTP endpoint collects an answer.

- `permissionHandler`: return `ClaudeCodeClient.allow(updatedInput,
  updatedPermissions)` or `deny(message, interrupt)`. All native permission
  metadata remains available in `Request.payload()`. An allow without
  updatedInput preserves the original input. A missing handler denies requests
  that reach the host; it does not auto-approve them.
- `hook(event, matcher, timeout, handler)`: registers callback IDs at initialize.
  Hook names and output fields use native spelling; all hook events are supported
  without maintaining an enum.
- `sdkMcpServer(name, handler)`: registers a host MCP server with the CLI.
  The handler processes `payload().message` as JSON-RPC and returns its response.
  A completed future containing null acknowledges an MCP notification.
- `elicitationHandler`: answers form/URL elicitation with native
  `action`/`content`. A missing handler declines.
- `userDialogHandler(kinds, handler)`: declares the dialogs the application can
  render. An unrecognized kind should return `{"behavior":"cancelled"}`.
  With no handler the client leaves the request for the native default/deadline.

An incoming `control_cancel_request` cancels the worker/future and signals the
request. Late answers are suppressed. For manual asynchronous routing, a handler
may return null and later call `Request.respond` or `respondError`; those methods
accept the complete native control-response payload. Permission decisions,
question answers and hook/MCP replies are the application's responsibility.

## Events, persistence and lifecycle

Every non-control native envelope is delivered in order: text/thinking/tool
deltas, messages, tool results, task events, compaction/reset, retries, rate limits,
usage, suggestions, unknown future events and transcript mirrors. The client
retains no unbounded in-memory conversation. Stderr has a separate callback and a
bounded diagnostic tail.

The event listener is the durability boundary: `query` completes only after the
corresponding result has passed through it. A listener failure stops the process
and fails pending work. A full event queue fails the connection explicitly.
The owning application chooses retention, replay/projection, database transactions
and whether to retry a failed storage write. `transcript_mirror` delivers native
entries; this client does not materialize external-store transcripts back into
native files or implement the TypeScript SDK's SessionStore adapter.

Control replies remain readable while a callback is pending. Do not wait for a
future event/query/termination from inside the ordered event callback itself.
Control and query deadlines use owned timers, and user callbacks execute away
from the timer and stdout reader.

A query timeout or cancellation only stops waiting; use `interrupt` to stop
native work. Cancelling/timing out a control request sends native cancellation.
Neither path retries a prompt. An unexpected EOF, nonzero exit, malformed JSON,
oversized frame or broken pipe fails pending work with an explicit cause.

Use `close()` on a worker; process termination can briefly block. Await
`termination()` before disposing the event storage. It completes after queued
events and the final close notification, including close-during-launch. Close is
idempotent and kills only the owned child process and descendants.

After restart create a new client with `resume(confirmedNativeId)` and the original
working directory. Native session files must still exist. Initialization is not
proof that a particular resume loaded successfully: inspect turn results/errors.
Never silently create another ID or replay the original prompt after an uncertain
submission.

## Verification

Tests are maintained in the consuming UCAI checkout:

```powershell
ant test-claude-client
ant -Dclaude.ambiguousCommands=false test-claude-client
ant test-claude-native
ant test-claude-live
```

The first two use a deterministic subprocess fixture; they test correlation,
defaults, multimodal input, full events, permission cancellation, hooks, MCP,
dialogs, result errors, transport failure, queue overflow, startup/shutdown races
and both Windows argument modes. The native probe initializes Claude, reads
capabilities/version/MCP status and exercises SDK MCP discovery without a prompt.
The live test sends real bounded model turns, verifies context recall after a
process restart and exercises a read-only in-process MCP echo tool, a host
permission callback, a PreToolUse hook and JSON-schema structured output.

Native test transcripts belong to Claude's native history. These checks do not
create UCAI project/session rows. UCAI's Claude-specific database tables, common
session adapter, transcript projection and UI/HTTP selection are integration work
above this shared client.
