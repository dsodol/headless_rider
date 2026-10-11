package com.sodol.ucai.project;

import java.util.Map;

/** The two independent libraries and default selections offered by every project. */
public enum PromptType {
    SYSTEM("System"), INITIAL("Initial");

    public final String label;
    PromptType(String label) { this.label = label; }

    public Map<String, String> library(ProjectDefaults defaults) {
        return switch (this) { case SYSTEM -> defaults.systemPrompts; case INITIAL -> defaults.initialPrompts; };
    }

    public String selection(ProjectDefaults defaults) {
        return switch (this) { case SYSTEM -> defaults.systemPrompt; case INITIAL -> defaults.initialPrompt; };
    }

    public String source(ProjectDefaults defaults) {
        return switch (this) { case SYSTEM -> defaults.systemPromptSource; case INITIAL -> defaults.initialPromptSource; };
    }

    public void select(ProjectDefaults defaults, String name, String source) {
        switch (this) {
            case SYSTEM -> { defaults.systemPrompt = name; defaults.systemPromptSource = source; }
            case INITIAL -> { defaults.initialPrompt = name; defaults.initialPromptSource = source; }
        }
    }
}
