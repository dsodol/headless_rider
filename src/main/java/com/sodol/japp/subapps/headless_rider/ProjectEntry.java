package com.sodol.japp.subapps.headless_rider;

import java.util.ArrayList;
import java.util.List;

/**
 * Per-project (directory) settings for HeadlessRider chat sessions.
 */
public class ProjectEntry {
    public String path;
    public int nextSessionNumber = 1;
    public String defaultPromptName;
    public String defaultInitialPrompt;
    public String defaultModel;
    public String projectInstructions;
    public List<String> defaultMcpDirs = new ArrayList<>();
}
