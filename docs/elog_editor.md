# ElogEditor in HeadlessRider

The SWT Elog editor (`com.sodol.japp.subapps.elog_editor`, migrated from the elog_ide project on
2026-09-11) edits `.elog` documents inside HeadlessRider and Codex UI. It keeps the documents, the
files, the backups, the project registrations and the MCP guided-reading tools; everything that
reads Elog is asked of **ElogIdeWeb**, the language service of the elog_ide project, which runs as
its own process on this machine (default `http://127.0.0.1:9610`, see elog_ide `docs/ElogIdeWeb.md`).

## Division of work

| Here (HeadlessRider) | ElogIdeWeb |
| --- | --- |
| Editor frames: CodeMirror in an offline WebView2, the Java string as document of record, find bar, source pane, check pane | Grammar (per engine version, reloaded when its files change) |
| File IO through `ElogFile` (encoding, BOM, line endings preserved, atomic saves), backups, external-change detection | Index of every registered project, incremental on its two-second poll |
| Project registry: `ElogProjects.json` written by the project frames | Reads the same file when it changes on disk; indexes and reports status per project |
| MCP tools `guided_reading_list_editors` and `guided_reading_highlight_row` for chat sessions | Analysis, assistance and check of the texts sent to it |

## How language handling works

- **Colouring.** After the analysis delay (Options, default 500 ms) the editor posts its text to the
  analyze route and applies the spans, extend-selection ranges, bracket pairs and syntax issues that
  come back, provided the document is still at the same revision.
- **Assistance.** Completion, definition, hover and usages post the text, offset and the preferred
  project, plus the unsaved texts of the other open editors as `buffers`, so cross-file resolution
  sees what was typed. Replies are dropped when the document, its path or the registrations changed
  in between.
- **Check.** The document as typed or a whole project, through the check route; the report shows in
  the check pane or the project frame's Check tab with links back into the editors.
- **Poll.** Every two seconds the subapp reads the status route: reachability, engines with their
  grammar and index revisions, projects with status, file counts and errors, and the default syslib.
  A changed grammar revision re-analyzes every open editor.
- **Service down.** Editing, saving and backups keep working. The last colouring stays on screen,
  the status bar shows "ElogIdeWeb unreachable at …", assistance answers with that message, and
  everything resumes when the next poll succeeds.

## Projects

Projects are managed only here, in SWT: the Elog projects tree (New menu → Elog projects), the
per-project frame with Properties and Check, and the project form (name, source directories, syslib
as the service's default or a custom directory, engine version from the service's list). The
registrations are written to `ElogProjects.json` (Options → ElogEditor → Projects file; empty means
this application's configuration directory under `data_runtime`). ElogIdeWeb must be pointed at the
same file: Options → ElogIdeWeb → Projects file. It re-reads the file on its poll when the size or
modification time changed; nothing about projects goes over HTTP.

## Options (Options → ElogEditor)

ElogIdeWeb server URL, projects file, tab width, line spacing, analysis delay, match case, editor
font, ligatures, the six syntax colours, last directory, and the editor resource directory. The
resources (editor.html, the bridge scripts, CodeMirror) live here in `data/elog_editor`; ElogIdeWeb
serves the same files for its browser page (its Options → Editor resource directory defaults to
`../headless_rider/data/elog_editor`). Editor behaviour, keys and the MCP guided reading are
described in `docs/ElogEditor.md`, brought over with the editor; its sections on in-process grammar
handling and the port 9600 API describe the old ElogIDE and no longer apply.

## Files

- `src/main/java/com/sodol/headless_rider/elog/`: `ElogWebClient` (the HTTP client, asynchronous,
  results as records), and copies of the elog_ide API records `Analysis`, `AssistResult`,
  `CheckReport`, `Project`, plus `ElogProjectRegistry`, `ElogFile`, `ElogBackup`. The copies must
  stay in step with `com.sodol.elog_engine` in elog_ide, in particular the registry file format.
- `src/main/java/com/sodol/japp/subapps/elog_editor/`: the subapp, the editor frame, the project
  frames, form and dialog, the check report view, the find bar, the source pane and the two MCP tools.
- `src/main/java/com/sodol/japp/subapps/elog_ide_client/`: the separate Elog IDE tab that shows
  ElogIdeWeb's own browser page in a WebView2, for the same-as-in-the-browser view.

## Verification

The service side is covered by `ElogIdeWebChecks` in elog_ide (analyze route, text and buffers on
assist and check, grammar revision, projects file watch). The editor itself is verified
interactively: open a `.elog` file with ElogIdeWeb running and stopped, watch the status bar,
trigger completion and go to definition across two files, run Check on a document and a project,
register a project here and see its status arrive from the service.
