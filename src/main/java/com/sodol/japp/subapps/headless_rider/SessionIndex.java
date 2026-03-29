package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class SessionIndex {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private static final ObjectMapper mapper = new ObjectMapper();

    private final Path chatsDir;
    private final Path indexFile;
    private final List<SessionEntry> sessions = new ArrayList<>();
    private final Map<String, Integer> nextSessionNumbers = new HashMap<>();
    private final Map<String, String> defaultPrompts = new HashMap<>();

    public SessionIndex(Path chatsDir) {
        this.chatsDir = chatsDir;
        this.indexFile = chatsDir.resolve("index.json");
    }

    public static class SessionEntry {
        public String sessionId;
        public int sessionNumber;
        public String chatName;
        public String workingDirectory;
        public String createdAt;
        public String fileName;
        public String systemPrompt;
        public String initialPrompt;
        public String model;
    }

    public List<SessionEntry> getSessions() {
        return sessions;
    }

    /**
     * Get all known working directories, including those with no remaining sessions.
     */
    public Set<String> getKnownDirectories() {
        return nextSessionNumbers.keySet();
    }

    public Map<String, String> getDefaultPrompts() {
        return defaultPrompts;
    }

    public String getDefaultPrompt(String workingDirectory) {
        return defaultPrompts.get(workingDirectory);
    }

    public void setDefaultPrompt(String workingDirectory, String promptName) {
        defaultPrompts.put(workingDirectory, promptName);
        save();
    }

    public void addDirectory(String dir) {
        if (!nextSessionNumbers.containsKey(dir)) {
            nextSessionNumbers.put(dir, 1);
            save();
        }
    }

    public SessionEntry findBySessionId(String sessionId) {
        for (SessionEntry entry : sessions) {
            if (entry.sessionId.equals(sessionId)) {
                return entry;
            }
        }
        return null;
    }

    public void load() {
        if (!Files.exists(indexFile)) {
            log.info("No index file found, rebuilding from session files");
            rebuildFromFiles();
            return;
        }

        try {
            String json = Files.readString(indexFile, StandardCharsets.UTF_8);
            JsonNode root = mapper.readTree(json);

            sessions.clear();
            nextSessionNumbers.clear();
            defaultPrompts.clear();

            JsonNode sessionsNode = root.path("sessions");
            if (sessionsNode.isArray()) {
                for (JsonNode node : sessionsNode) {
                    SessionEntry entry = new SessionEntry();
                    entry.sessionId = node.path("sessionId").asText("");
                    entry.sessionNumber = node.path("sessionNumber").asInt(0);
                    entry.chatName = node.path("chatName").asText("");
                    entry.workingDirectory = node.path("workingDirectory").asText("");
                    entry.createdAt = node.path("createdAt").asText("");
                    entry.fileName = node.path("fileName").asText("");
                    entry.systemPrompt = node.path("systemPrompt").asText(null);
                    entry.initialPrompt = node.path("initialPrompt").asText(null);
                    entry.model = node.path("model").asText(null);
                    sessions.add(entry);
                }
            }

            JsonNode numbersNode = root.path("nextSessionNumbers");
            if (numbersNode.isObject()) {
                var it = numbersNode.fields();
                while (it.hasNext()) {
                    var field = it.next();
                    nextSessionNumbers.put(field.getKey(), field.getValue().asInt(1));
                }
            }

            JsonNode promptsNode = root.path("defaultPrompts");
            if (promptsNode.isObject()) {
                var it = promptsNode.fields();
                while (it.hasNext()) {
                    var field = it.next();
                    defaultPrompts.put(field.getKey(), field.getValue().asText(""));
                }
            }

            log.info("Loaded session index: {} sessions", sessions.size());
        } catch (Exception e) {
            log.error("Failed to load session index, rebuilding", e);
            rebuildFromFiles();
        }
    }

    public void save() {
        try {
            Files.createDirectories(chatsDir);

            ObjectNode root = mapper.createObjectNode();

            ArrayNode sessionsArray = root.putArray("sessions");
            for (SessionEntry entry : sessions) {
                ObjectNode node = sessionsArray.addObject();
                node.put("sessionId", entry.sessionId);
                node.put("sessionNumber", entry.sessionNumber);
                node.put("chatName", entry.chatName);
                node.put("workingDirectory", entry.workingDirectory);
                node.put("createdAt", entry.createdAt);
                node.put("fileName", entry.fileName);
                if (entry.systemPrompt != null) {
                    node.put("systemPrompt", entry.systemPrompt);
                }
                if (entry.initialPrompt != null) {
                    node.put("initialPrompt", entry.initialPrompt);
                }
                if (entry.model != null) {
                    node.put("model", entry.model);
                }
            }

            ObjectNode numbersNode = root.putObject("nextSessionNumbers");
            for (var e : nextSessionNumbers.entrySet()) {
                numbersNode.put(e.getKey(), e.getValue());
            }

            ObjectNode promptsNode = root.putObject("defaultPrompts");
            for (var e : defaultPrompts.entrySet()) {
                promptsNode.put(e.getKey(), e.getValue());
            }

            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);
            Files.writeString(indexFile, json, StandardCharsets.UTF_8);

            log.debug("Saved session index: {} sessions", sessions.size());
        } catch (Exception e) {
            log.error("Failed to save session index", e);
        }
    }

    public SessionEntry addSession(String sessionId, String chatName, String workingDirectory, String createdAt, String fileName, String systemPrompt, String initialPrompt, String model) {
        SessionEntry entry = new SessionEntry();
        entry.sessionId = sessionId;
        entry.chatName = chatName;
        entry.workingDirectory = workingDirectory;
        entry.createdAt = createdAt;
        entry.fileName = fileName;
        entry.systemPrompt = systemPrompt;
        entry.initialPrompt = initialPrompt;
        entry.model = model;

        int num = nextSessionNumbers.getOrDefault(workingDirectory, 1);
        entry.sessionNumber = num;
        nextSessionNumbers.put(workingDirectory, num + 1);

        sessions.add(entry);
        save();

        log.info("Added session #{} '{}' (uuid={}) for {}", num, chatName, sessionId, workingDirectory);
        return entry;
    }

    public void removeSession(String sessionId) {
        sessions.removeIf(e -> e.sessionId.equals(sessionId));
        save();
    }

    /**
     * Remove a directory and all its sessions from the index.
     * @return file names of removed sessions (for disk deletion)
     */
    public List<String> removeDirectory(String dir) {
        List<String> removedFiles = new ArrayList<>();
        sessions.removeIf(e -> {
            if (dir.equals(e.workingDirectory)) {
                if (e.fileName != null) removedFiles.add(e.fileName);
                return true;
            }
            return false;
        });
        nextSessionNumbers.remove(dir);
        defaultPrompts.remove(dir);
        save();
        return removedFiles;
    }

    public int countSessionsForDirectory(String dir) {
        int count = 0;
        for (SessionEntry e : sessions) {
            if (dir.equals(e.workingDirectory)) count++;
        }
        return count;
    }

    public void rebuildFromFiles() {
        sessions.clear();
        nextSessionNumbers.clear();

        if (!Files.isDirectory(chatsDir)) {
            log.info("Chats directory does not exist, nothing to rebuild");
            return;
        }

        try (var stream = Files.list(chatsDir)) {
            stream
                .filter(p -> p.getFileName().toString().endsWith(".json"))
                .filter(p -> !p.getFileName().toString().equals("index.json"))
                .sorted()
                .forEach(this::importSessionFile);
        } catch (IOException e) {
            log.error("Failed to scan chats directory for rebuild", e);
        }

        save();
        log.info("Rebuilt session index: {} sessions", sessions.size());
    }

    private void importSessionFile(Path file) {
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (lines.isEmpty()) return;

            JsonNode header = mapper.readTree(lines.get(0));
            String sessionId = header.path("sessionId").asText(null);
            if (sessionId == null) return;

            String chatName = header.path("chatName").asText("");
            String workingDirectory = header.path("workingDirectory").asText("");
            String createdAt = header.path("createdAt").asText("");
            String systemPrompt = header.path("systemPrompt").asText(null);
            String initialPrompt = header.path("initialPrompt").asText(null);
            String model = header.path("model").asText(null);

            SessionEntry entry = new SessionEntry();
            entry.sessionId = sessionId;
            entry.chatName = chatName;
            entry.workingDirectory = workingDirectory;
            entry.createdAt = createdAt;
            entry.fileName = file.getFileName().toString();
            entry.systemPrompt = systemPrompt;
            entry.initialPrompt = initialPrompt;
            entry.model = model;

            int num = nextSessionNumbers.getOrDefault(workingDirectory, 1);
            entry.sessionNumber = num;
            nextSessionNumbers.put(workingDirectory, num + 1);

            sessions.add(entry);
        } catch (Exception e) {
            log.warn("Failed to import session file: {}", file, e);
        }
    }
}
