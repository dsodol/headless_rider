# UCAI Session Data Access

How an agent running inside a UCAI session (Claude Code, Codex, Qwen, Claude API) can and cannot reach UCAI's own session data. Written from the source as of 2026-10-25.

## 1. Summary

There are two independent mechanisms. Only the second one reaches session data.

| Mechanism | What it exposes | Reaches session data? |
|-----------|-----------------|-----------------------|
| Per-session MCP server (`SessionMcpServer`) | Files inside the session sandbox, plus desktop tools | No |
| UCAI HTTP API (`UcaiHttpServer`) | Projects, sessions, saved events, runtime status | Yes, read-only by default |

Session data itself lives in PostgreSQL. It is never written to a file, so the file tools cannot see it. The HTTP API is the only bridge.

## 2. Where session data lives

All tables sit in the schema `ucai_project_management` (constant `ProjectStore.SCHEMA`).

| Table | Created by | Content |
|-------|------------|---------|
| `project` | `ProjectStore` | Project catalogue, defaults, prompt libraries |
| `session` | `SessionStore.initialize` | Common metadata: id, project, number, name, ai, agent type, working directory, state, archived, revision; for a branch, `parent_session_id` (the session it was made from) and `branch_sequence` (the first of the parent's events it did not copy). A session counts as archived while it or any session above it is (`Session.effectiveArchived`) |
| `claude_session` | `ClaudeStore.initialize` | Claude config (jsonb), native session id, draft, next event number |
| `claude_event` | `ClaudeStore.initialize` | The journalled protocol events: sequence, time, direction (`in`, `out`, `local`), payload (jsonb) |
| `claude_http_command` | `SessionCommands` | Receipts for commands submitted through the HTTP API |

Codex, Qwen and Anthropic API agents have their own tables of the same shape; `AgentType` selects the store.

Source: `src/main/java/com/sodol/ucai/session/SessionStore.java`, `src/main/java/com/sodol/ucai/claude/ClaudeStore.java`.

## 3. Mechanism 1: the per-session MCP server (no session data)

Every UCAI session starts a private loopback MCP server, `com.sodol.ucai.session.SessionMcpServer`. The agent's `ucai` tool set comes from here.

- `SessionMcpServer.registerTools` builds a `SandboxRegistryRealPaths` from the session's working directory plus `SessionConfig.mcpDirectories`. These become the roots the file tools can see.
- With `developmentTools` on, `HeadlessRiderTools.registerTools` adds the full file, git, build, run and debug tools. Off, `registerReadOnlyTools` adds only read, list, glob, grep, tail, diff and delta.
- With `mcpDesktopTools` on, `SessionChatFrame.AgentListener.registerMcpTools` adds the permission prompt tool and asks every subapp implementing `McpToolContributor` for its tools (guided reading, for example). The session is identified to contributors as `ucai:<sessionId>`.
- API-based agents (Qwen, Anthropic) call the same `registerTools` in process instead of over HTTP.

None of these tools query the database. The sandbox is about files, not sessions.

Source: `src/main/java/com/sodol/ucai/session/SessionMcpServer.java`, `src/main/java/com/sodol/japp/subapps/headless_rider/HeadlessRiderTools.java`, `src/main/java/com/sodol/japp/subapps/ucai/SessionChatFrame.java` (inner class `AgentListener`).

## 4. Mechanism 2: the UCAI HTTP API (session data)

`com.sodol.ucai.http.UcaiHttpServer` serves `/api/v1` on `127.0.0.1`. Two hosts exist:

- **UcaiSubapp** hosts it inside the japp UI when the option "Serve read-only HTTP API" is checked. It is read-only: every POST is refused with 405. It writes the discovery file `data_runtime/http-api-app.json`.
- **UcaiHttpApi** (`main` in `src/main/java/com/sodol/ucai/http/UcaiHttpApi.java`) is the standalone, SWT-free CLI. It is read-write and writes `data_runtime/http-api-<port>.json`.

### 4.1 Discovery and authentication

The discovery file holds `url`, `pid`, `tokenFile` and `schema`. The bearer token is in `data_runtime/http-api-token`, generated on first use, shared by both hosts.

A request is accepted only if all of these hold (`UcaiHttpServer.authenticate`):

1. `Host` header equals the literal loopback address and port the server bound.
2. No `Origin` header is present (browser requests are refused).
3. `Authorization: Bearer <token>` matches the token file, compared in constant time.

Example:

```
GET http://127.0.0.1:<port>/api/v1/sessions
Authorization: Bearer <contents of data_runtime/http-api-token>
```

### 4.2 Read routes

| Route | Returns |
|-------|---------|
| `GET health` | Application, schema, working directory; proves the database is reachable |
| `GET projects` | Project catalogue |
| `GET projects/{id}` | One project |
| `GET prompts/system`, `GET prompts/initial` | Prompt libraries with revision |
| `GET sessions[?projectId=]` | Session metadata list |
| `GET sessions/{id}` | Metadata plus agent config, native id, draft, revision (`AgentType.load`) |
| `GET sessions/{id}/events?after=N&limit=M` | Saved events after sequence N, up to M (1..1000, default 200). Response carries `events`, `nextCursor`, `hasMore` |
| `GET sessions/{id}/runtime` | Live status of a session driven through this server: open, writable, active, status, pending requests |
| `GET sessions/{id}/commands/{commandId}` | Receipt of a submitted command |

### 4.3 Write routes (standalone CLI only)

`POST sessions` creates a session. `POST sessions/{id}/commands` enqueues an action for an `ApiSession`: `connect`, `send`, `interrupt`, `answer`, `model`, `configure`, `draft`, `models`, `channel`, `close`. `POST sessions/{id}/delete`, `POST projects/{id}/archive`, `POST projects/{id}/delete` and `POST shutdown` also exist. The in-app host refuses all of them.

### 4.4 Event payloads

The `events` route returns rows of `claude_event` as stored: raw protocol JSON, not a rendered transcript. `ClaudeStore.storable` replaces U+0000 with U+FFFD before writing because jsonb rejects it. Everything else is byte-for-byte what the agent sent or received.

## 5. How an in-session agent can reach its own data

The token file and the discovery file are inside the project directory, and the project directory is a sandbox root. So an agent with the `ucai` tools can:

1. `read_file` on `data_runtime/http-api-app.json` to get the URL.
2. `read_file` on `data_runtime/http-api-token` to get the bearer token.
3. `http_request` with the `Authorization` header against `GET sessions/{id}/events`.

This works only while the in-app HTTP API option is on, or a standalone `UcaiHttpApi` is running. If that access is unwanted, uncheck the option or keep `data_runtime` out of the session's sandbox.

## 6. Concurrency notes

- `SessionStore.acquire` takes a PostgreSQL advisory lock per session for the lifetime of a connection. Only one UCAI process (UI window or API process) may drive input to a session at a time. Reading events does not take the lock.
- Every update checks `revision`; a stale revision raises 409 from the HTTP API.
