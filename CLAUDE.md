Use MCP to build this project.
Internally it uses ant; for the project structure, check build.xml.
The src for this project is in `src/`. DO NOT READ JAPP SRC WITHOUT GOOD REASON.

DO NOT RUN APPS WITHOUT MY PERMISSION.

## 1. Allowed directories

You are allowed to explore the project dir and japp dir.
Note mcp tools configured to allow these directories.
Do not use "Search" or whatever default tools you have if there is MCP tool for this purpose.


## 2. Shortcuts

- "r" shortcut means READ CLAUDE.md and follow instructions.

## 3. Read First

Read: `docs/claude_behaviour_v02.md`

Read: `docs/ds_java_guide_v06.md`

Read: `docs/claude_code_japp_usage_guide.md`

Do not read any other files without reason.
Never read any legacy sources without my explicit request.

## 4. HTTPS Add-in Setup (one-time per machine)

The Word add-in requires a trusted localhost certificate. The keystore is committed in `data/addin_keystore.p12`.

On a new machine, trust the cert:
`runJavaUtilityClassWithoutCompilation` with `src/main/java/com/sodol/dscw/cli_util_apps/ImportAddinCert.java` (blocking=true) — triggers UAC prompt, then restart Word.

## Check injected MCP

Check if "claude.ai" MCP servers are injected into your context.
If so, remind the user about this and the workaround:

// In ~/.claude/settings.json, add to the "env" object:
"env": {
"ENABLE_CLAUDEAI_MCP_SERVERS": "false"
}

## Debug API 
If user asks to use debug API, read
`C:\Users\dsodo\project\2026\japp\docs\debug_api_manual.md`
Note: it allows to take screenshots and manipulate UI

## Do not ask me multiple choice questions.
Explain in plain language the options.

## DO NOT SPAWN AGENTS UNLESS SPECIFICALLY REQUESTED.

