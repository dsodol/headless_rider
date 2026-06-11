package com.sodol.japp.subapps.headless_rider;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-project (directory) settings for HeadlessRider chat sessions.
 */
public class ProjectEntry {
    public String path;
    public int nextSessionNumber = 1;
    public String defaultPromptName;
    public Map<String, String> initialPrompts = new LinkedHashMap<>();
    public String defaultInitialPromptName;
    public String defaultModel;
    public String projectInstructions;
    public List<String> defaultMcpDirs = new ArrayList<>();
}
