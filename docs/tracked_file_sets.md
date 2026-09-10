# Tracked file sets

Claude and ChatGPT web frames, CC UI, and Codex UI all use
com.sodol.japp.shared.TrackedFilesPanel in the japp source tree.

Sets are stored once in {cloudStoragePath}/file_sets.json. Every frame reads and
edits that library. Sets created in one frame are available in Sets... in the others.
Each chat's chosen set IDs are stored separately in file_sets.json.selections.json,
keyed by its frame class and UUID. Frames have no set-save callbacks.

- Sets... creates, edits, deletes, and chooses shared sets. Cancel discards dialog edits.
- Add... adds files to the selected shared set. With no unambiguous target, it opens Sets....
- Remove on a set stops using it in this chat. Remove on a file changes the shared set.
  Neither action deletes files from disk.
- Double-click or Re-read selected inserts instructions for files or entire sets.
- Web frames apply the set's prefix rewrite and instruction template.
- Agent frames insert re-read followed by the original local path. Their dialog shows
  that actual preview and preserves the disabled web transformation settings.

Open panels refresh after library edits; revealing a tab or frame also reloads the
library. Dialog saves merge the sets that changed, preserving unrelated edits and
reporting a conflict if the same set was changed elsewhere.

Old agent string lists and old web local/flat file lists are imported into named
shared sets on first open. Old chosen references are retained. Migration saves the
set before its references and can retry without creating another copy.

## Transcript file links

CC UI, Codex UI and the Codex participant recognize filename:line references in
messages, inline code and code blocks using all files in their chat's chosen sets.
The original local paths are used. Directory suffixes and absolute paths also work;
ambiguous bare names remain plain text. Edits to the selected sets update existing
transcript links without reloading the transcript. Reloading the tracked-files tab
or revealing the host frame picks up edits made by another app.

Clicks go through FileBrowser2's registered file-open handlers and the same extension
settings as double-clicking a file there. A handler receives a path and a 1-based
line number; zero retains the normal saved position. Elog reveals the line in its
editor, including when its WebView is still loading. FileViewer selects the source
line, switching HTML/Markdown to source if necessary. DS MD, DSML and TinyMCE show
the saved source inside the existing editor frame, with Back to editor returning
to its document and preserving unsaved edits. Lines past the end select the last
line. Missing files or unavailable editors report an error.

Non-UI link checks: com.sodol.japp.cli_util_apps.test.TrackedFileLinksChecks.
JavaScript matcher cases are in src/test/js/tracked_file_links_checks.js; run
runTrackedFileLinkChecks(createTrackedFileMatcher) with TrackedFileLinks.SCRIPT loaded.

Non-UI regression checks: com.sodol.japp.cli_util_apps.test.FileSetChecks.
Run through the MCP Ant build tool with target run, mainclass set to that class,
and runargs set to --wd followed by the headless_rider working directory.
