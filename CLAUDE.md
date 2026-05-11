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

## Writing literal \XXXXX escapes to files

Symptom: when a Write/Edit tool argument contains the contiguous substring backslash + lowercase u + 4 hex digits, Claude's output pipeline normalises it to the corresponding Unicode glyph BEFORE the tool sees it. Result: file gets the 3-byte UTF-8 encoding of the character instead of the 6-byte literal escape.

Why: pattern-based normalisation on the contiguous \XXXXX shape during JSON serialisation of tool arguments. Tools themselves are byte-exact; the loss happens upstream.

Workaround: never let \u sit adjacent in a single tool argument. Build the literal sequence on disk from fragments.

Stricter rule: in any single Edit, `new_string` must not contain backslash AND `u`+4hex at the same time. Even non-adjacent. The normalisation fires more often than you expect.

1. First Edit: get the backslash and a non-conflicting placeholder onto disk. E.g. write `\PLACEHOLDER` where the escape should end up. Old/new can both contain `\` because no `u`+4hex is adjacent.
2. Second Edit: replace just `PLACEHOLDER` with `u2261`. Critical: `new_string` is `u2261` with NO backslash. The backslash already on disk fuses with the new `u2261` to form the literal `\u2261` -- but the fusion happens on disk, not in your message.
3. Verify with Read after each Edit. If the disk still shows the glyph, repeat with a different placeholder.

Generalisation: any time a transformation layer mangles a specific byte pattern, never let that pattern exist in a single message — assemble it on disk from fragments that don't trigger the transform.

