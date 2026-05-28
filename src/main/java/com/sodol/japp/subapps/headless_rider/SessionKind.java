package com.sodol.japp.subapps.headless_rider;

/**
 * Which runner opens a session: the headless WebView chat frame
 * ({@link HeadlessRiderFrame}) or the interactive terminal frame
 * ({@link ClaudeCodeUiFrame}).
 *
 * <p>This is the session's <em>created-as / default-open</em> kind, not an intrinsic
 * type — either runner can open any session (both drive Claude Code with the same
 * {@code --session-id}/{@code --resume <uuid>}). It only seeds the double-click
 * default; the context menu lets the user pick explicitly.</p>
 *
 * <p>{@link #key} is the stable string persisted in {@code index.json} and the session
 * header. {@code "headless"} is the default and is omitted when written.</p>
 */
public enum SessionKind {
    HR("headless"),
    CC_UI("cc_ui");

    public final String key;

    SessionKind(String key) {
        this.key = key;
    }

    /** Map a persisted key back to a kind; unknown/null ⇒ {@link #HR} (the default). */
    public static SessionKind fromKey(String key) {
        return CC_UI.key.equals(key) ? CC_UI : HR;
    }
}
