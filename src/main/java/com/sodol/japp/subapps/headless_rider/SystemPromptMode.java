package com.sodol.japp.subapps.headless_rider;

/**
 * How a session's custom system prompt is applied to the {@code claude} CLI.
 *
 * <p>{@link #NONE} omits the prompt flags entirely so Claude Code uses its own
 * built-in default; {@link #APPEND} and {@link #REPLACE} map to
 * {@code --append-system-prompt-file} / {@code --system-prompt-file}.</p>
 */
public enum SystemPromptMode {
    NONE,    // no custom prompt -- claude uses its own default
    APPEND,  // --append-system-prompt-file (custom prompt added to CC default)
    REPLACE; // --system-prompt-file (custom prompt replaces CC default)

    /** Back-compat for old session headers that only stored the appendSystemPrompt boolean. */
    static SystemPromptMode fromLegacyAppend(boolean append) {
        return append ? APPEND : REPLACE;
    }
}
