package com.sodol.headless_rider.apps;

import com.sodol.japp.core.BaseApp;

/**
 * Codex UI: the shell with the Codex UI subapp (interactive OpenAI Codex CLI sessions)
 * force-enabled. Sibling of {@link HeadlessRider}.
 */
public class CodexUI extends BaseApp {

    @Override
    protected boolean isSubappAlwaysEnabled(String className) {
        if (className.equals("com.sodol.japp.subapps.codex_ui.CodexUiSubapp")) {
            return true;
        }
        return className.equals("com.sodol.japp.subapps.elog_ide_client.ElogIdeClientSubapp")
                || className.equals("com.sodol.japp.subapps.elog_editor.ElogEditorSubapp");
    }

    public static void main(String[] args) {
        new CodexUI().run(args);
    }

}
