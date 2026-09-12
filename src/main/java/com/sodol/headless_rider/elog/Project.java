// Copy of com.sodol.elog_engine.Project from the elog_ide project: the registration shared with
// ElogIdeWeb through ElogProjects.json. Keep in step with that class.
package com.sodol.headless_rider.elog;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A registered Elog project, shared by every host and engine version.
 *
 * @param roots  source directories; every .elog file below any of them is a project file. Directories
 *               may nest and may be shared between projects, so a file can belong to several projects.
 * @param syslib the system library, referenced after the project's own files; null means the host default
 * @param engine version of the engine that analyzes this project; empty means the host's first engine
 */
public record Project(String id, String name, List<Path> roots, Path syslib, String engine) {
    public Project {
        if (roots == null || roots.isEmpty()) {
            throw new IllegalArgumentException("An Elog project needs at least one source directory.");
        }
        roots = normalize(roots);
        if (syslib != null) syslib = syslib.toAbsolutePath().normalize();
        if (engine == null) engine = "";
    }

    /** A project on the host's default engine. */
    public Project(String id, String name, List<Path> roots, Path syslib) {
        this(id, name, roots, syslib, "");
    }

    private static List<Path> normalize(List<Path> directories) {
        Set<Path> normalized = new LinkedHashSet<>();
        for (Path directory : directories) normalized.add(Objects.requireNonNull(directory).toAbsolutePath().normalize());
        return List.copyOf(normalized);
    }

    /** Same project with another syslib, used to fill in the host default. */
    public Project withSyslib(Path library) { return new Project(id, name, roots, library, engine); }

    public Project withEngine(String version) { return new Project(id, name, roots, syslib, version); }

    /** True when the file lies below one of the project's source directories. */
    public boolean contains(Path file) {
        for (Path root : roots) if (inside(file, root)) return true;
        return false;
    }

    /** True when the file lies below the project's syslib. */
    public boolean references(Path file) { return inside(file, syslib); }

    public static boolean inside(Path file, Path directory) {
        return file != null && directory != null && file.startsWith(directory);
    }

    /**
     * The project giving {@code file} its context: the preferred project when it contains the file,
     * otherwise the first registered project containing it, otherwise the preferred project when the
     * file lies in its syslib (navigation into the library keeps the originating context), otherwise
     * the first project whose syslib holds it, else null. Pass projects with their syslib filled in
     * (the host default applied) so library files of such projects resolve.
     */
    public static Project forFile(List<Project> projects, Path file, String preferredId) {
        Project first = null;
        for (Project project : projects) {
            if (!project.contains(file)) continue;
            if (project.id().equals(preferredId)) return project;
            if (first == null) first = project;
        }
        if (first != null) return first;
        Project library = null;
        for (Project project : projects) {
            if (!project.references(file)) continue;
            if (project.id().equals(preferredId)) return project;
            if (library == null) library = project;
        }
        return library;
    }
}
