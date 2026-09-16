package com.sodol.japp.subapps.headless_rider;

import java.util.ArrayList;
import java.util.List;

/**
 * Single source of truth for Claude Code's selectable built-in tools and the launch-flag
 * strings derived from a chosen subset.
 *
 * <p>{@code --tools} (comma-joined) restricts which built-in tools exist; {@code --allowed-tools}
 * (space-joined, plus the hr-mcp wildcard) auto-approves them. Both are derived from the same
 * selection, so checking a tool both exposes it and auto-approves it.</p>
 *
 * <p>Stateless holder: all members are static. Keeping the list in one place means a launch
 * that rejects a name can be fixed by editing this single constant.</p>
 */
public final class CcBuiltinTools {
    private CcBuiltinTools() {}

    /** The full set offered as checkboxes, in display order. */
    public static final List<String> ALL = List.of(
            "Task", "Bash", "Glob", "Grep", "Read", "Edit", "Write", "NotebookEdit",
            "WebFetch", "WebSearch", "TodoWrite", "BashOutput", "KillShell", "ExitPlanMode", "Skill");

    /** Default selection — the historical hardcoded set (read-mostly). */
    public static final List<String> DEFAULT = List.of("WebFetch", "WebSearch");

    /** The hr-mcp bridge tools are always auto-approved regardless of the built-in selection. */
    private static final String MCP_WILDCARD = "mcp__hr-mcp__*";

    /** Keep known names in canonical order. Null uses DEFAULT; an empty selection disables every built-in tool. */
    public static List<String> sanitize(List<String> sel) {
        if (sel == null) return new ArrayList<>(DEFAULT);
        List<String> out = new ArrayList<>();
        for (String name : ALL) {
            if (sel.contains(name)) out.add(name);
        }
        return out;
    }

    /** Comma-joined value for {@code --tools}. */
    static String toolsFlag(List<String> sel) {
        return String.join(",", sanitize(sel));
    }

    /** Space-joined value for {@code --allowed-tools}, with the hr-mcp wildcard appended. */
    static String allowedToolsFlag(List<String> sel) {
        return String.join(" ", sanitize(sel)) + " " + MCP_WILDCARD;
    }

    /** Human-readable comma-and-space list for display (e.g. the Properties tab). */
    public static String displayList(List<String> sel) {
        List<String> tools = sanitize(sel);
        return tools.isEmpty() ? "None (MCP tools only)" : String.join(", ", tools);
    }
}
