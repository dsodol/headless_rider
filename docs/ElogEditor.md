# ElogEditor

ElogEditor is the japp subapp of this project for editing `.elog` documents. Its sources are `src/main/java/com/sodol/japp/subapps/elog_editor` (subapp, editor and project frames, MCP tools) and `src/main/java/com/sodol/headless_rider/elog` (`ElogWebClient`, the project registry, and the neutral records `Analysis`, `AssistResult`, `CheckReport`). The editor keeps the buffers and files; everything that reads Elog — grammar, index, assistance, checks — is done by **ElogIdeWeb**, the language service of the elog_ide project (`docs/ElogIdeWeb.md` there), over HTTP on `127.0.0.1`. This project holds no grammar, parser or resolver code. ElogIdeWeb registers engine versions (`v1`, an interpreted ANTLR grammar; `astra_2026_09_11`, a hand-written parser with the reasoning), and each project names the engine that analyzes it.

## Language service

Options → ElogEditor → **ElogIdeWeb server URL** names the service (default `http://127.0.0.1:9610`). The subapp polls `/api/status` every two seconds: reachability, the engines with their grammar state and revisions, and the projects with their index status. When an engine replaced its grammar, every open document is re-analyzed. While the service is unreachable, editing, saving and find keep working, colours stay as they were, and the status line and the projects frame say so; the next poll reconnects.

Each document is sent to `/api/analyze` after the analysis delay (Options → ElogEditor → analysis delay) and coloured from the answer: token spans with an ink name, syntax ranges for Extend selection, matching bracket offsets, and syntax issues. The service chooses the engine through the document's project; a file outside every project is analyzed by the default engine. Inks and the Options colours:

| Ink | Appearance |
| --- | --- |
| `keyword` | Bold keyword colour |
| `predicate` | Predicate colour |
| `comment` | Comment colour |
| `string` | String colour |
| `number` | Number colour |
| `operator` | Operator colour (also the package root `◆`) |
| `bracket` | Bracket colour |
| `error` | Error colour and wavy underline |

File → **Reload Elog grammar** asks the service to rebuild its grammars (`v1` re-reads its files in elog_ide's `data/elog/v1`; the Astra engine's grammar is Java and reloads with a restart of ElogIdeWeb). File → **Reindex Elog projects** asks for a complete re-read of every project. The **Syntax** toolbar button shows the engine's grammar status and the syntax issues of the current document.

## Opening the editor

Enable `elog_editor.ElogEditorSubapp` in Options → Subapps of a japp application built with these sources (HeadlessRider, Codex UI). Use File → New → ElogEditor document, the **EL** toolbar button, or File → Open in ElogEditor. Double-clicking an `.elog` file in the file browser opens it in ElogEditor while the subapp is enabled. An already-open file activates its existing tab.

Each document has a `SectionedBar3` toolbar, matching the other japp editor frames: Projects, Source, Save, Save as, Reload, Refresh Source, Undo, Redo, Find, Replace, Check, Syntax, the collaboration session chooser and the MCP mode checkbox. Save, Reload, Undo, and Redo availability follows the document state. The toolbar uses the application's font setting; document text and line numbers use ElogEditor's editor font.

The editor is CodeMirror in a WebView2, with the bridge scripts of `data/elog_editor` (see Files and settings). It provides a light theme, line numbers, syntax colours, bracket matching and completion, syntax details, literal find/replace, undo/redo, and line editing commands. Pinned saved documents restore their file, caret position, and scroll position through japp's frame persistence. Unsaved buffer contents are not persisted across a restart; closing a dirty document, exiting, or disabling the subapp prompts to save, discard, or cancel.

Right-click in the editor and use **Ligatures** to turn the selected font's ligatures on or off. This controls visual joining of character sequences such as `=>`. The setting defaults to off, applies immediately to all ElogEditor tabs, and is saved with the editor preferences. It is also available in MCP mode and does not change document text.

## Source view

The **Source** toolbar button shows a read-only source pane beside the editor and fills it with the current document, including unsaved edits. **Refresh Source** takes a new snapshot directly from the editor and positions the source caret at the editor's caret. The snapshot stays unchanged while you type, so use Refresh Source to inspect later changes.

The source pane supports selection, Copy, and Select all. Ctrl+F opens its own literal, case-insensitive find bar; Enter or F3 finds the next match, Shift+Enter or Shift+F3 finds the previous match, and Escape closes the bar. Searching and selecting source text do not move the editing caret. The source pane remains read-only in both ordinary editing and MCP mode.

Drag the divider to resize the panes. Source visibility and the split width are saved with each saved document and restored when it is reopened.

## Projects and code assistance

The **Elog projects** frame is a project tree, like an IDE's project explorer. It is a singleton in the lower-left panel, listed under ElogEditorSubapp in the tab bar's **Show Hidden** menu, and also reachable from the **Projects** toolbar button, File → New → **Elog projects**, and the editor context menu. Each project is a top-level node with its **source directories** and its **syslib**. Directories expand lazily to subdirectories and `.elog` files; double-clicking a file opens it in ElogEditor with that project's context.

**New project** on the toolbar or the context menu opens the project dialog. It edits every property at once: the name, the list of source directories (add, remove; at least one is required), the syslib as either the service's default from ElogIdeWeb's options or a custom directory with a Browse button, and the **engine**: the service's default or one of the versions it registers, listed from the last status. Choosing the first source directory while the name is empty fills the name with the directory's name. Validation is live: an empty name, a missing source directory, or an unavailable directory disables OK and shows the reason; a duplicate name, a missing default syslib, or an engine the service does not register is shown as a warning. Cancel leaves the registration unchanged.

Double-clicking a project, or **Open**, **Properties** or **Check** in its context menu, opens the **project frame** in the centre panel, one per project, restored when pinned. It has two tabs:

- **Properties** shows the same form as the dialog under a toolbar with **Apply** and **Revert**. Apply is enabled only for a valid, changed form; it rewrites the registration, which the service picks up on its next poll, and refreshes the tree. When the registration changes elsewhere the form reloads it; when the project is removed the frame closes.
- **Check** asks the service to verify every file of the project with the project's engine and renders the report in a WebView2. The toolbar has **Check** and an **Include syslib** checkbox, on by default, which adds the syslib files to the checked set; the syslib always serves name resolution either way. The setting is saved with the pinned frame. Open unsaved buffers are sent along, so the check sees what is typed. The report lists, per file with line and column, syntax issues, unknown `$keywords` (with a spelling suggestion), and names that do not resolve the way Go to definition resolves them: an unresolved plain name is an error, an unresolved member after a dot a warning. File names and `line:column` are links: clicking one opens the file in ElogEditor with this project's context and places the caret there. The report page is served in-process and loads nothing from the network.

**Check** on an editor's toolbar verifies that document as typed, saved or not, and opens a check log pane under the editor. The document is resolved against its project's context, or standalone when it belongs to no project. The pane has a status line, a **Close** button, and the same report as the project check; clicking a `line:column` moves the caret in this editor. The split between editor and log is saved with the document.

The context menu also offers quick actions. On a project: add a source directory, reindex, remove the registration. On a source directory: remove it (a project keeps at least one). On any directory: refresh. Closing the projects frame hides it; indexing and assistance stay active.

- **Source directories** define the project's files: every `.elog` file below any of them, recursively. Directories may nest and the same directory may belong to several projects, so a file can be in more than one project. One project seeing another's code is done by adding that code's directory to both.
- **Syslib** is consulted after the project's own files. A project without its own syslib uses the service's default syslib directory; the tree shows that with "(default)".
- **Engine** is the ElogIdeWeb version that indexes, analyzes and checks the project. The empty setting means the service's default.

A file in several projects takes the context of the project it was opened from in the tree, or the project it was navigated from; otherwise the first registered project containing it. The chosen project is saved per document and restored when it is reopened. The editor status line names the project in use. Assistance resolves names in that project's files first, then its syslib. A syslib file takes the context and engine of the project owning the syslib. Registrations are stored in `ElogProjects.json`, version 5 (`id`, `name`, `roots`, `syslib`, `engine`), by default inside the application's configuration directory; Options → ElogEditor → projects file points elsewhere. Earlier versions load unchanged and the file is rewritten in the current format when saved. ElogIdeWeb reads the same file (point its Options → Projects file at it) and re-reads it when it changes.

The service indexes projects in the background, including closed files. Open tabs contribute their current unsaved text with every assistance and check request. **Reindex** forces a complete re-read. Project rows show only the name; a project whose indexing reported errors gets the red alert icon, and its tooltip lists the status, directories and errors. The line under the tree shows the selected project's file count and state, and the editor status line shows the same for the current document.

- **Ctrl+Space** requests completion. Suggestions also appear after a dot or two identifier characters. Enter, Tab, or a click accepts the selected suggestion; Escape dismisses it. Typing inside the word narrows the open list case-insensitively without another request, and Backspace widens it; the list closes when nothing matches or the caret leaves the word. Suggestions show their kind and source file. Text changes only when a suggestion is accepted. What is offered depends on the engine: `v1` completes visible names, members and keywords; the Astra engine completes `$keywords` and no names yet.
- **Ctrl+B** or Ctrl+click goes to a declaration. Multiple matches appear in a chooser.
- Hovering over a name, or **Ctrl+Q**, shows its declaration, preceding line comments, and source location.
- **Alt+F7** lists references across the current project and syslib (`v1` only). Select a result to open its location.
- These commands are also available in the context menu. MCP mode allows information and navigation; completion insertion remains disabled.

Assistance is source-level: it does not execute Elog or perform the complete Omega inference. What each engine resolves is described in elog_ide's documentation (`docs/ElogIdeWeb.md`, `docs/astra_2026_09_11.md`).

## MCP collaboration

Run ElogEditor in the same application as HeadlessRider, Claude Code UI, or Codex UI. The hosting application must compile both source trees; HeadlessRider and Codex UI do not reference ElogEditor directly but call every loaded `com.sodol.japp.core.McpToolContributor` when they create a session's MCP context, and `ElogEditorSubapp` implements that interface to register the guided reading tools. The toolbar's session chooser lists open chats from all enabled providers, including a short session id to distinguish equal titles. Save the document, select its collaboration session, then check **MCP mode**. The checkbox remains unavailable while the document is unsaved or dirty, or no available session is selected.

MCP mode makes the document read-only, including editing shortcuts, clipboard mutations, undo/redo, snippets, Replace, and Save as. Find, copy, navigation, and syntax colors remain available. External changes reload every two seconds even in background tabs. Invalid or temporarily missing files keep the last good buffer and show an error in the status line; polling retries automatically. Reloads clear undo history and the MCP row marker.

The file's selected session and MCP mode are saved immediately under `ElogEditorFiles/<document-id>.json` in the application's configuration directory. A closed or unavailable session remains selected by identity; another chat is never substituted automatically. The file stays read-only until MCP mode is turned off. Changing session or turning MCP mode off clears the marker. Switching modes first reads the current file, and keeps the existing mode if that read fails.

While ordinary user editing is enabled, ElogEditor uses the same in-process file protection as TinyMCE. MCP mode releases its protection so the existing MCP file tools can write the file, subject to their sandbox roots.

### Guided reading tools

HeadlessRider and Codex UI register two tools on each chat's MCP context. Currently ElogEditor supports guided reading.

Call `guided_reading_list_editors` with `{}` to enumerate eligible editors. It returns only open documents with MCP mode enabled, the calling live session selected, and paths accessible within that session's file sandbox. Background tabs are included. Each entry contains `path`, `title`, `editorType`, `lineCount`, `highlightedRow` (1-based or null), and `visible`. With no eligible documents, it returns `{"editors":[]}`.

Enumeration is read-only: it does not reload files, change markers, activate tabs, or move the caret. Row counts describe the current editor buffers. Use a returned path with `guided_reading_highlight_row`:

```json
{"path":"C:/path/to/integer.elog","row":42,"reveal":true}
```

- `path` must name an already-open document and be accessible in the caller's file sandbox.
- `row` is a required 1-based integer. Use `"row":null` to clear the marker.
- A successful response includes `path`, `row`, `lineCount`, `rowText`, and `revealed`. `rowText` is the exact text of the highlighted row in the synchronized editor buffer, preserving whitespace and excluding the line ending. An empty row returns `""`; clearing the marker returns `null`. Text and row count are captured together when applying the highlight, including when `reveal` is false.
- `reveal` defaults to true: show the editor and scroll the row into view. False leaves tab visibility and scrolling unchanged.
- Only the selected chat can apply or clear a marker, and MCP mode must be enabled. The caller's identity comes from the server context, not from tool arguments.
- The tool synchronizes external changes before validating the row, then paints a pale full-row background, including the line-number gutter. Caret, selection, and syntax foreground colors are preserved. Only one row is highlighted per file.
- Invalid rows, closed files, disabled MCP mode, unavailable sessions, and session mismatches return explicit errors. Text changes clear the marker.

The new tool registration becomes available after rebuilding and restarting the hosting application/MCP sessions.

## Keyboard commands

Commands follow the default IntelliJ IDEA Windows keymap for the supported editing operations. Other navigation keys retain CodeMirror's standard text behavior.

| Shortcut | Action |
| --- | --- |
| Ctrl+S | Save all open Elog documents |
| Ctrl+Z / Ctrl+Shift+Z | Undo / redo |
| Ctrl+X / Ctrl+C / Ctrl+V | Cut / copy / paste; cut and copy use the current line when nothing is selected |
| Ctrl+A | Select all |
| Ctrl+D | Duplicate line or selection |
| Ctrl+Y | Delete line |
| Alt+Shift+Up / Down | Move selected lines |
| Tab / Shift+Tab | Indent / unindent |
| Ctrl+/ / Ctrl+Shift+/ | Toggle line / block comment |
| Ctrl+Shift+J | Join lines |
| Enter | New line with indentation |
| Shift+Enter | New line below |
| Ctrl+Alt+Enter | New line above |
| Ctrl+W / Ctrl+Shift+W | Extend / shrink selection |
| Ctrl+F / Ctrl+R | Find / replace |
| F3 / Shift+F3 | Find next / previous |
| Ctrl+G | Go to line, optionally `line:column` |
| Ctrl+Space | Complete code |
| Ctrl+B / Ctrl+click | Go to definition |
| Ctrl+Q | Quick information |
| Alt+F7 | Find usages |
| Ctrl+Shift+M | Go to matching bracket |
| Alt+Left / Right | Previous / next Elog editor tab in the same panel |
| Ctrl+F4 | Close the document |
| Escape in the find bar | Close the find bar |

Search is literal and offers Match case, Replace, and Replace all. This version does not include multiple carets, folding, or a language formatter.

Brackets complete as in IntelliJ IDEA. Typing `(`, `[`, `{`, `⟪` or `«` inserts the pair with the caret inside when the next character is a line end, whitespace, a closing bracket, `;` or `,`; with a selection it wraps the selection. Typing a closing bracket, or `;`, that is already ahead of the caret steps over it. Backspace between an empty pair removes both. Nothing is paired inside a comment or a string literal. When nothing follows on the line and the caret is not inside call arguments, `;` is appended after the closing bracket, because an Elog sentence ends with `;` at top level and inside every bracket group: `ch, Character(ch) -> {` becomes `{};` and Enter inside gives the block ending in `};`. The call test is the Astra parser's: an opener directly after a name, number, string, `◆` or closing bracket is a call, and `{` and `«` are never calls. The same script serves ElogIdeWeb's page.

## Files and settings

UTF-8 files (with or without BOM) and UTF-16 files with a BOM retain their encoding, BOM, and existing line endings. New documents use UTF-8 without BOM and CRLF. Inserted lines use the opened document's first line delimiter. Invalid encoded input is reported instead of silently replaced.

Saves write a sibling temporary file and replace the destination, requesting an atomic move where supported. A save failure keeps the buffer dirty. External file changes are checked while a document is visible and again before saving; overwriting an externally changed document requires confirmation. Reload file reads the new contents after confirming any unsaved changes.

Options → ElogEditor holds the ElogIdeWeb server URL, the projects file, tab width, line spacing, analysis delay, search case preference, editor font, ligatures, the syntax colours, the last directory, and the editor resource directory. They are stored in `ElogEditor.json` inside the application's configuration directory. The editor's web resources (`editor.html`, CodeMirror, `editor_bridge.js`, `editor_assistance.js`) are read from `data/elog_editor` relative to the working directory, configurable through the resource directory option; a setting still naming the old `../elog_ide/data/elog_editor` location is moved here automatically. ElogIdeWeb serves the same files for its browser page, so editing behaviour is shared. Project registrations are stored separately in `ElogProjects.json`.

## Developer verification

The language side is checked in elog_ide: `ElogIdeWebChecks` exercises every route of the service, and `AstraChecks` the Astra engine's analysis, assistance, checks and runs. This project has no headless ElogEditor check; the frames need SWT and a WebView2. The repository's `CLAUDE.md` requires permission before running tests or applications.

After approval, check collaboration in a separate application instance with temporary files:

1. Open a saved file and two chat sessions. Confirm MCP mode is unavailable until a session is selected, and unavailable while the buffer is dirty.
2. Enable MCP mode. Try typing, Cut/Paste, Ctrl+D, Ctrl+Y, comments, indentation, Undo/Redo, Replace/Replace all, snippets, and Save as. Confirm document bytes and text remain unchanged while Find, copy, selection, and navigation work.
3. Call `guided_reading_list_editors` from both sessions. Confirm each sees only its assigned MCP-mode editors within its sandbox, including background tabs, and receives an empty list when none qualify. Confirm metadata matches each buffer and enumeration leaves focus, selection, scroll, and marker unchanged. Call `guided_reading_highlight_row` through the selected session's MCP context using a returned path. Check first/last/empty rows, replacement of a marker, `row:null`, and `reveal:false`. Check the background and gutter while syntax colors, caret, and selection remain intact.
4. Reject calls from the other session, with mode off, with an unopened file, outside sandbox roots, with missing/fractional/zero/out-of-range rows, or after the selected session closes.
5. Modify the temporary file externally, including in a background tab. Confirm automatic reload and marker clearing, immediate reload before a highlight call, and no Undo of external changes. Temporarily remove the file or write invalid UTF-8; confirm the last good buffer survives and polling recovers after restoration.
6. Switch sessions and modes; close and reopen the document, then restart the test instance. Confirm per-file settings restore, unavailable sessions do not retarget, and user-mode MCP file protection is released on mode change and close.
7. Change app and editor font sizes and resize the editor panel. Check toolbar wrapping, line numbers, and full-row painting.
8. Stop ElogIdeWeb while a document is open. Confirm editing and saving continue, the status line reports the service as unreachable, and colours and assistance return once it is started again.

For highlight responses, compare `rowText` with the actual highlighted row, including indentation, trailing spaces, Unicode, empty rows, external reloads, and `reveal:false`. Clearing must return `rowText:null`.

These collaboration checks have been prepared, not executed.
