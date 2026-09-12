// Copy of com.sodol.elog_engine.ElogProjectRegistry from the elog_ide project. HeadlessRider writes
// ElogProjects.json with this class and ElogIdeWeb reads it with its own; the format must match.
package com.sodol.headless_rider.elog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ElogProjects.json, version 5: {@code {"version":5,"projects":[{"id","name","roots":[…],"syslib","engine"}]}}.
 * Earlier versions load unchanged: version 3 include directories become source directories, the
 * single {@code root} of versions 1 and 2 becomes the only source directory, and a missing
 * {@code engine} means the host's first engine.
 */
public final class ElogProjectRegistry {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();

    private ElogProjectRegistry() {}

    public static List<Project> read(Path file) throws IOException {
        log.trace("Reading Elog project configuration {}", file);
        if (!Files.exists(file)) return List.of();
        JsonNode root = JSON.readTree(Files.readString(file));
        if (root == null || !root.path("projects").isArray()) throw new IOException("Invalid Elog projects file: " + file);
        List<Project> projects = new ArrayList<>();
        for (JsonNode node : root.path("projects")) {
            String id = required(node, "id");
            String name = required(node, "name");
            List<Path> directories = new ArrayList<>(readRoots(node));
            for (JsonNode include : node.path("includes")) {
                if (!include.isTextual() || include.asText().isBlank()) throw new IOException("Invalid Elog include directory.");
                directories.add(Path.of(include.asText()));
            }
            String library = node.path("syslib").asText("");
            Path syslib = library.isBlank() ? null : Path.of(library);
            projects.add(new Project(id, name, directories, syslib, node.path("engine").asText("")));
        }
        validate(projects);
        return List.copyOf(projects);
    }

    private static List<Path> readRoots(JsonNode project) throws IOException {
        JsonNode roots = project.get("roots");
        if (roots == null) return List.of(Path.of(required(project, "root")));
        if (!roots.isArray() || roots.isEmpty()) {
            throw new IOException("An Elog project needs at least one source directory.");
        }
        List<Path> result = new ArrayList<>();
        for (JsonNode root : roots) {
            if (!root.isTextual() || root.asText().isBlank()) {
                throw new IOException("Invalid Elog project source directory.");
            }
            result.add(Path.of(root.asText()));
        }
        return result;
    }

    private static void validate(List<Project> projects) throws IOException {
        Set<String> ids = new HashSet<>();
        for (Project project : projects) {
            if (!ids.add(project.id())) throw new IOException("Duplicate Elog project: " + project.name());
        }
    }

    private static String required(JsonNode node, String key) throws IOException {
        String value = node.path(key).asText("");
        if (value.isBlank()) throw new IOException("Elog project is missing " + key);
        return value;
    }

    public static void write(Path file, List<Project> projects) throws IOException {
        validate(projects);
        ObjectNode root = JSON.createObjectNode();
        root.put("version", 5);
        ArrayNode entries = root.putArray("projects");
        for (Project project : projects) {
            ObjectNode entry = entries.addObject();
            entry.put("id", project.id());
            entry.put("name", project.name());
            ArrayNode roots = entry.putArray("roots");
            for (Path directory : project.roots()) roots.add(directory.toString());
            entry.put("syslib", project.syslib() == null ? "" : project.syslib().toString());
            entry.put("engine", project.engine());
        }
        log.trace("Writing Elog project configuration {}", file);
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), ".elog-projects-", ".tmp");
        try {
            Files.writeString(temporary, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
