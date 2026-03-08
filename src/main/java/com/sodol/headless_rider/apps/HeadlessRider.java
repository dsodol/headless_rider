package com.sodol.headless_rider.apps;

import com.sodol.japp.core.BaseApp;

public class HeadlessRider extends BaseApp {

    @Override
    protected boolean isSubappAlwaysEnabled(String className) {
        if (className.equals("com.sodol.japp.subapps.headless_rider.HeadlessRiderSubapp")) {
            return true;
        }
        return false;
    }

    public static void main(String[] args) {
        new HeadlessRider().run(args);
    }

}
