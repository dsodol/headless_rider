package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Per-session MCP directory configuration.
 * Stored as a JSON file alongside the session file: {timestamp}_{uuid}_mcp.json
 */
public class SessionMcpConfig {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper mapper = new ObjectMapper();

    private List<String> dirs = new ArrayList<>();

    public List<String> getDirs() {
        return dirs;
    }

    public void setDirs(List<String> dirs) {
        this.dirs = dirs;
    }

    /**
     * Load from JSON file. Returns default (empty dirs) if file doesn't exist or fails.
     */
    public static SessionMcpConfig load(Path file) {
        if (file == null || !Files.exists(file)) {
            return new SessionMcpConfig();
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            return mapper.readValue(json, SessionMcpConfig.class);
        } catch (Exception e) {
            log.error("Failed to load MCP config from {}", file, e);
            return new SessionMcpConfig();
        }
    }

    /**
     * Save to JSON file.
     */
    public void save(Path file) {
        if (file == null) return;
        try {
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(this);
            Files.writeString(file, json, StandardCharsets.UTF_8);
            log.debug("Saved MCP config to {}", file);
        } catch (Exception e) {
            log.error("Failed to save MCP config to {}", file, e);
        }
    }
}
