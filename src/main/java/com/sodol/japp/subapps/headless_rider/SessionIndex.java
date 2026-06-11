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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class SessionIndex {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private static final ObjectMapper mapper = new ObjectMapper();

    private final Path chatsDir;
    private final Path indexFile;
    private final List<SessionEntry> sessions = new ArrayList<>();
    private final List<ProjectEntry> projects = new ArrayList<>();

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
        /** Created-as / default-open runner: "headless" (default) or "cc_ui". */
        public String kind;
    }

    public List<SessionEntry> getSessions() {
        return sessions;
    }

    public List<ProjectEntry> getProjects() {
        return projects;
    }

    // =========================================================================
    // Project access
    // =========================================================================

    public ProjectEntry getProject(String dir) {
        for (ProjectEntry p : projects) {
            if (dir.equals(p.path)) return p;
        }
        return null;
    }

    public ProjectEntry getOrCreateProject(String dir) {
        ProjectEntry p = getProject(dir);
        if (p == null) {
            p = new ProjectEntry();
            p.path = dir;
            projects.add(p);
        }
        return p;
    }

    // =========================================================================
    // Backward-compatible API (delegates to ProjectEntry)
    // =========================================================================

    public Set<String> getKnownDirectories() {
        Set<String> dirs = new LinkedHashSet<>();
        for (ProjectEntry p : projects) dirs.add(p.path);
        return dirs;
    }

    public String getDefaultPrompt(String workingDirectory) {
        ProjectEntry p = getProject(workingDirectory);
        return p != null ? p.defaultPromptName : null;
    }

    public void setDefaultPrompt(String workingDirectory, String promptName) {
        getOrCreateProject(workingDirectory).defaultPromptName = promptName;
        save();
    }

    public void clearDefaultPrompt(String workingDirectory) {
        ProjectEntry p = getProject(workingDirectory);
        if (p != null) {
            p.defaultPromptName = null;
            save();
        }
    }

    public Map<String, String> getInitialPrompts(String workingDirectory) {
        ProjectEntry p = getProject(workingDirectory);
        return p != null ? p.initialPrompts : null;
    }

    public void setInitialPrompts(String workingDirectory, Map<String, String> prompts) {
        getOrCreateProject(workingDirectory).initialPrompts = new LinkedHashMap<>(prompts);
        save();
    }

    public String getDefaultInitialPromptName(String workingDirectory) {
        ProjectEntry p = getProject(workingDirectory);
        return p != null ? p.defaultInitialPromptName : null;
    }

    public void setDefaultInitialPromptName(String workingDirectory, String name) {
        getOrCreateProject(workingDirectory).defaultInitialPromptName = name;
        save();
    }

    public void clearDefaultInitialPromptName(String workingDirectory) {
        ProjectEntry p = getProject(workingDirectory);
        if (p != null) {
            p.defaultInitialPromptName = null;
            save();
        }
    }

    public List<String> getDefaultMcpDirs(String workingDirectory) {
        ProjectEntry p = getProject(workingDirectory);
        return p != null ? p.defaultMcpDirs : null;
    }

    public void setDefaultMcpDirs(String workingDirectory, List<String> dirs) {
        getOrCreateProject(workingDirectory).defaultMcpDirs = new ArrayList<>(dirs);
        save();
    }

    public void clearDefaultMcpDirs(String workingDirectory) {
        ProjectEntry p = getProject(workingDirectory);
        if (p != null) {
            p.defaultMcpDirs = new ArrayList<>();
            save();
        }
    }

    /**
     * Update every project's defaultPromptName from oldName to newName.
     * Caller is responsible for invoking save() afterward.
     */
    public int renameDefaultPrompt(String oldName, String newName) {
        if (oldName == null) return 0;
        int count = 0;
        for (ProjectEntry p : projects) {
            if (oldName.equals(p.defaultPromptName)) {
                p.defaultPromptName = newName;
                count++;
            }
        }
        return count;
    }

    public void addDirectory(String dir) {
        if (getProject(dir) == null) {
            getOrCreateProject(dir);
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

    // =========================================================================
    // Load / Save
    // =========================================================================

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
            projects.clear();

            // Load sessions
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
                    entry.kind = node.path("kind").asText(null);
                    sessions.add(entry);
                }
            }

            // New format: projects array
            JsonNode projectsNode = root.path("projects");
            if (projectsNode.isArray()) {
                for (JsonNode node : projectsNode) {
                    ProjectEntry p = new ProjectEntry();
                    p.path = node.path("path").asText("");
                    p.nextSessionNumber = node.path("nextSessionNumber").asInt(1);
                    p.defaultPromptName = node.path("defaultPromptName").asText(null);
                    JsonNode initialPromptsNode = node.path("initialPrompts");
                    if (initialPromptsNode.isObject()) {
                        var it = initialPromptsNode.fields();
                        while (it.hasNext()) {
                            var field = it.next();
                            p.initialPrompts.put(field.getKey(), field.getValue().asText(""));
                        }
                    }
                    p.defaultInitialPromptName = node.path("defaultInitialPromptName").asText(null);
                    // Legacy single default initial prompt -> migrate into the library
                    String legacyInitial = node.path("defaultInitialPrompt").asText(null);
                    if (legacyInitial != null && p.initialPrompts.isEmpty()) {
                        p.initialPrompts.put("default", legacyInitial);
                        p.defaultInitialPromptName = "default";
                    }
                    p.defaultModel = node.path("defaultModel").asText(null);
                    p.projectInstructions = node.path("projectInstructions").asText(null);
                    JsonNode mcpDirsNode = node.path("defaultMcpDirs");
                    if (mcpDirsNode.isArray()) {
                        for (JsonNode dirNode : mcpDirsNode) {
                            p.defaultMcpDirs.add(dirNode.asText());
                        }
                    }
                    projects.add(p);
                }
                log.info("Loaded session index: {} sessions, {} projects", sessions.size(), projects.size());
            } else {
                // Old format: migrate from nextSessionNumbers + defaultPrompts
                log.info("Migrating old index format to projects");
                JsonNode numbersNode = root.path("nextSessionNumbers");
                JsonNode promptsNode = root.path("defaultPrompts");

                if (numbersNode.isObject()) {
                    var it = numbersNode.fields();
                    while (it.hasNext()) {
                        var field = it.next();
                        ProjectEntry p = getOrCreateProject(field.getKey());
                        p.nextSessionNumber = field.getValue().asInt(1);
                    }
                }
                if (promptsNode.isObject()) {
                    var it = promptsNode.fields();
                    while (it.hasNext()) {
                        var field = it.next();
                        getOrCreateProject(field.getKey()).defaultPromptName = field.getValue().asText(null);
                    }
                }
                // Save in new format
                save();
                log.info("Migrated session index: {} sessions, {} projects", sessions.size(), projects.size());
            }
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
                if (entry.systemPrompt != null) node.put("systemPrompt", entry.systemPrompt);
                if (entry.initialPrompt != null) node.put("initialPrompt", entry.initialPrompt);
                if (entry.model != null) node.put("model", entry.model);
                if (entry.kind != null && !"headless".equals(entry.kind)) node.put("kind", entry.kind);
            }

            ArrayNode projectsArray = root.putArray("projects");
            for (ProjectEntry p : projects) {
                ObjectNode node = projectsArray.addObject();
                node.put("path", p.path);
                node.put("nextSessionNumber", p.nextSessionNumber);
                if (p.defaultPromptName != null) node.put("defaultPromptName", p.defaultPromptName);
                if (p.initialPrompts != null && !p.initialPrompts.isEmpty()) {
                    ObjectNode initialPromptsNode = node.putObject("initialPrompts");
                    for (Map.Entry<String, String> e : p.initialPrompts.entrySet()) {
                        initialPromptsNode.put(e.getKey(), e.getValue());
                    }
                }
                if (p.defaultInitialPromptName != null) node.put("defaultInitialPromptName", p.defaultInitialPromptName);
                if (p.defaultModel != null) node.put("defaultModel", p.defaultModel);
                if (p.projectInstructions != null) node.put("projectInstructions", p.projectInstructions);
                if (p.defaultMcpDirs != null && !p.defaultMcpDirs.isEmpty()) {
                    ArrayNode mcpDirsArray = node.putArray("defaultMcpDirs");
                    for (String dir : p.defaultMcpDirs) {
                        mcpDirsArray.add(dir);
                    }
                }
            }

            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);
            Files.writeString(indexFile, json, StandardCharsets.UTF_8);

            log.debug("Saved session index: {} sessions, {} projects", sessions.size(), projects.size());
        } catch (Exception e) {
            log.error("Failed to save session index", e);
        }
    }

    // =========================================================================
    // Session management
    // =========================================================================

    public SessionEntry addSession(String sessionId, String chatName, String workingDirectory,
                                   String createdAt, String fileName, String systemPrompt,
                                   String initialPrompt, String model) {
        return addSession(sessionId, chatName, workingDirectory, createdAt, fileName,
                systemPrompt, initialPrompt, model, "headless");
    }

    public SessionEntry addSession(String sessionId, String chatName, String workingDirectory,
                                   String createdAt, String fileName, String systemPrompt,
                                   String initialPrompt, String model, String kind) {
        SessionEntry entry = new SessionEntry();
        entry.sessionId = sessionId;
        entry.chatName = chatName;
        entry.workingDirectory = workingDirectory;
        entry.createdAt = createdAt;
        entry.fileName = fileName;
        entry.systemPrompt = systemPrompt;
        entry.initialPrompt = initialPrompt;
        entry.model = model;
        entry.kind = kind;

        ProjectEntry project = getOrCreateProject(workingDirectory);
        entry.sessionNumber = project.nextSessionNumber;
        project.nextSessionNumber++;

        sessions.add(entry);
        save();

        log.info("Added session #{} '{}' (uuid={}) for {}", entry.sessionNumber, chatName, sessionId, workingDirectory);
        return entry;
    }

    public void removeSession(String sessionId) {
        sessions.removeIf(e -> e.sessionId.equals(sessionId));
        save();
    }

    public boolean renameSession(String sessionId, String newName) {
        SessionEntry entry = findBySessionId(sessionId);
        if (entry == null) return false;
        entry.chatName = newName;
        save();
        return true;
    }

    public List<String> removeDirectory(String dir) {
        List<String> removedFiles = new ArrayList<>();
        sessions.removeIf(e -> {
            if (dir.equals(e.workingDirectory)) {
                if (e.fileName != null) removedFiles.add(e.fileName);
                return true;
            }
            return false;
        });
        projects.removeIf(p -> dir.equals(p.path));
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

    // =========================================================================
    // Rebuild from files
    // =========================================================================

    public void rebuildFromFiles() {
        sessions.clear();
        projects.clear();

        if (!Files.isDirectory(chatsDir)) {
            log.info("Chats directory does not exist, nothing to rebuild");
            return;
        }

        try (var stream = Files.list(chatsDir)) {
            stream
                .filter(p -> p.getFileName().toString().endsWith(".json"))
                .filter(p -> !p.getFileName().toString().equals("index.json"))
                .filter(p -> !p.getFileName().toString().endsWith("_mcp.json"))
                .filter(p -> !p.getFileName().toString().endsWith("_cli_mcp.json"))
                .sorted()
                .forEach(this::importSessionFile);
        } catch (IOException e) {
            log.error("Failed to scan chats directory for rebuild", e);
        }

        save();
        log.info("Rebuilt session index: {} sessions, {} projects", sessions.size(), projects.size());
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
            String kind = header.path("kind").asText(null);

            SessionEntry entry = new SessionEntry();
            entry.sessionId = sessionId;
            entry.chatName = chatName;
            entry.workingDirectory = workingDirectory;
            entry.createdAt = createdAt;
            entry.fileName = file.getFileName().toString();
            entry.systemPrompt = systemPrompt;
            entry.initialPrompt = initialPrompt;
            entry.model = model;
            entry.kind = kind;

            ProjectEntry project = getOrCreateProject(workingDirectory);
            entry.sessionNumber = project.nextSessionNumber;
            project.nextSessionNumber++;

            sessions.add(entry);
        } catch (Exception e) {
            log.warn("Failed to import session file: {}", file, e);
        }
    }
}
