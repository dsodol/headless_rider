package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Library of named system prompts.
 * Stored as a JSON object mapping prompt name to prompt text.
 */
public class SystemPromptLibrary {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper mapper = new ObjectMapper();

    private final Map<String, String> prompts = new LinkedHashMap<>();

    public Map<String, String> getPrompts() {
        return prompts;
    }

    public String get(String name) {
        return prompts.get(name);
    }

    public void put(String name, String text) {
        prompts.put(name, text);
    }

    public void remove(String name) {
        prompts.remove(name);
    }

    /**
     * Rename a key while preserving its position in insertion order.
     * No-op if oldName doesn't exist or newName already exists (and differs from oldName).
     */
    public boolean rename(String oldName, String newName) {
        if (oldName == null || newName == null || oldName.equals(newName)) return false;
        if (!prompts.containsKey(oldName)) return false;
        if (prompts.containsKey(newName)) return false;

        Map<String, String> rebuilt = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : prompts.entrySet()) {
            if (e.getKey().equals(oldName)) {
                rebuilt.put(newName, e.getValue());
            } else {
                rebuilt.put(e.getKey(), e.getValue());
            }
        }
        prompts.clear();
        prompts.putAll(rebuilt);
        return true;
    }

    public static SystemPromptLibrary load(Path file) {
        SystemPromptLibrary lib = new SystemPromptLibrary();
        if (file == null || !Files.exists(file)) {
            return lib;
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            Map<String, String> map = mapper.readValue(json, new TypeReference<LinkedHashMap<String, String>>() {});
            lib.prompts.putAll(map);
            log.info("Loaded {} system prompts from {}", lib.prompts.size(), file);
        } catch (Exception e) {
            log.error("Failed to load system prompt library from {}", file, e);
        }
        return lib;
    }

    public void save(Path file) {
        if (file == null) return;
        try {
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(prompts);
            Files.writeString(file, json, StandardCharsets.UTF_8);
            log.debug("Saved system prompt library to {}", file);
        } catch (Exception e) {
            log.error("Failed to save system prompt library to {}", file, e);
        }
    }
}
