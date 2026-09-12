package com.sodol.headless_rider.apps;

import com.sodol.japp.core.BaseApp;

public class HeadlessRider extends BaseApp {

    @Override
    protected boolean isSubappAlwaysEnabled(String className) {
        if (className.equals("com.sodol.japp.subapps.headless_rider.HeadlessRiderSubapp")) {
            return true;
        }
        return className.equals("com.sodol.japp.subapps.elog_ide_client.ElogIdeClientSubapp")
                || className.equals("com.sodol.japp.subapps.elog_editor.ElogEditorSubapp");
    }

    public static void main(String[] args) {
        new HeadlessRider().run(args);
    }

}
