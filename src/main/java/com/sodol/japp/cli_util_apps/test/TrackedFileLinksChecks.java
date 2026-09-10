package com.sodol.japp.cli_util_apps.test;

import com.sodol.japp.subapps.headless_rider.TrackedFileLinks;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/** Non-UI checks for transcript names resolving only to the supplied tracked files. */
public class TrackedFileLinksChecks {
    private static int checks;

    public static void main(String[] args) {
        Path directory = Path.of(".").toAbsolutePath().normalize();
        Path first = directory.resolve("src/One.java");
        Path other = directory.resolve("tests/One.java");
        Path grammar = directory.resolve("logic/Rules.elog");
        TrackedFileLinks links = new TrackedFileLinks(directory, List.of(first, grammar));

        equal(first, links.resolve("One.java"), "Bare file name");
        equal(first, links.resolve("src/One.java"), "Path suffix");
        equal(first, links.resolve("src\\One.java"), "Windows separators");
        equal(first, links.resolve("SRC/ONE.JAVA"), "Case-insensitive name");
        equal(first, links.resolve(first.toString()), "Absolute path");
        equal(grammar, links.resolve("Rules.elog"), "Another chosen set's file");
        equal(null, links.resolve("Missing.java"), "Untracked file");
        equal(null, links.resolve("tests/One.java"), "Wrong qualifying directory");
        equal(null, links.resolve("../One.java"), "Parent traversal is not an alias");
        equal(null, links.resolve("https://host/One.java"), "URL is not a local alias");

        links = new TrackedFileLinks(directory, List.of(first, other, first));
        equal(null, links.resolve("One.java"), "Ambiguous bare names stay unresolved");
        equal(first, links.resolve("src/One.java"), "First duplicate identified by directory");
        equal(other, links.resolve("tests/One.java"), "Second duplicate identified by directory");
        equal(null, links.resolve("Rules.elog"), "Detached sets no longer resolve");
        equal(true, links.aliases().containsKey("one.java"), "Ambiguous alias suppresses shorter matches");

        links = new TrackedFileLinks(directory, List.of(first, first));
        equal(first, links.resolve("One.java"), "Same path in multiple sets is unambiguous");
        links = new TrackedFileLinks(directory, List.of(Path.of("src/../src/One.java")));
        equal(first, links.resolve("One.java"), "Relative tracked paths use the app working directory");

        Path spaced = directory.resolve("notes/My file [2].md");
        Path unicode = directory.resolve("logic/résumé.elog");
        links = new TrackedFileLinks(directory, List.of(spaced, unicode));
        equal(spaced, links.resolve("My file [2].md"), "Spaces and punctuation");
        equal(unicode, links.resolve("résumé.elog"), "Unicode file name");

        links = new TrackedFileLinks(directory, List.of());
        equal(null, links.resolve("One.java"), "An empty selection has no file links");
        equal(0, links.aliases().size(), "An empty selection has no aliases");

        if (System.getProperty("os.name").startsWith("Windows")) {
            links = new TrackedFileLinks(directory, List.of(first, Path.of(first.toString().toUpperCase())));
            equal(first, links.resolve("One.java"), "Windows path casing does not create ambiguity");
        }
        System.out.println("TrackedFileLinksChecks: " + checks + " checks passed");
    }

    private static void equal(Object expected, Object actual, String message) {
        checks++;
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + ": expected " + expected + ", got " + actual);
        }
    }
}
