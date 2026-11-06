package com.sodol.japp.subapps.headless_rider;

import com.sodol.japp.core.cfg.DS_Cfg;
import com.sodol.japp.core.cfg.DS_ORM;

/** A chat frame's fast track layout: whether the section shows and the split's weights. */
public class FastTrackCfg implements DS_Cfg {
    @DS_ORM protected boolean shown;
    @DS_ORM protected int transcriptWeight = 4;
    @DS_ORM protected int fastTrackWeight = 1;

    public FastTrackCfg() {
    }
}
