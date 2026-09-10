package com.sodol.japp.cli_util_apps.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.japp.subapps.codex_ui.CodexSessionFollower;
import com.sodol.japp.subapps.codex_ui.CodexTranscriptReader;
import com.sodol.japp.subapps.codex_ui.CodexTranscriptReader.Discovered;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** Non-UI regression checks. All rollouts are temporary fixtures under data_runtime. */
public class CodexSessionFollowerChecks {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TIMESTAMP = "2026-09-09T19:19:08Z";
    private static Path fixtureRoot;
    private static int checks;

    public static void main(String[] args) throws Exception {
        Path runtime = Path.of("data_runtime").toAbsolutePath().normalize();
        Files.createDirectories(runtime);
        fixtureRoot = Files.createTempDirectory(runtime, "codex-fork-checks-");
        try {
            followsForkAndKeepsTailing();
            resumedSessionIgnoresHistoricalForks();
            partialMetadataIsRetried();
            ambiguousSiblingsAreNotGuessed();
            unrelatedAndInvalidMetadataAreIgnored();
            System.out.println("CodexSessionFollowerChecks: " + checks + " checks passed");
        } finally {
            try (var paths = Files.walk(fixtureRoot)) {
                for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    private static void followsForkAndKeepsTailing() throws Exception {
        Path home = fixtureRoot.resolve("follow");
        Path cwd = fixtureRoot.resolve("work");
        String parentId = id(1), childId = id(2), grandchildId = id(3), lastId = id(4);
        Path parent = rollout(home, parentId, null, cwd);
        append(parent, message("user", "Retained prompt"));
        append(parent, message("assistant", "Abandoned answer ".repeat(200)));
        append(parent, envelope("response_item", JSON.createObjectNode()
                .put("type", "custom_tool_call_output").put("call_id", "patch")
                .put("output", "Failed to apply patch")));
        append(parent, envelope("event_msg", JSON.createObjectNode()
                .put("type", "turn_aborted").put("reason", "interrupted")));
        var oldTail = CodexTranscriptReader.parseFrom(parent, 0, false);
        equal(Files.size(parent), oldTail.nextOffset(), "Failure and interruption are fully consumed");

        CodexSessionFollower follower = follower(home, cwd);
        equal(null, follower.findFork(parentId), "No fork before editing a prompt");
        Path child = rollout(home, childId, parentId, cwd);
        append(child, message("user", "Retained prompt"));
        append(child, message("assistant", "New branch answer"));
        Discovered found = follower.findFork(parentId);
        discovered(child, childId, found, "Prompt edit follows its new rollout");
        equal(true, oldTail.nextOffset() > Files.size(child), "Fork is shorter than old cursor");
        equal(0, CodexTranscriptReader.parseFrom(parent, oldTail.nextOffset(), false).entries().size(),
                "The abandoned rollout has stopped growing");

        var newTail = CodexTranscriptReader.parseFrom(found.file(), 0, false);
        equal(List.of("Retained prompt", "New branch answer"),
                newTail.entries().stream().map(e -> e.text()).toList(),
                "Rebuilding from zero shows the branch without abandoned turns");
        equal(null, follower.findFork(childId), "A thread is not its own continuation");

        String next = JSON.writeValueAsString(message("assistant", "Still updating"));
        Files.writeString(child, next, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        var partial = CodexTranscriptReader.parseFrom(child, newTail.nextOffset(), false);
        equal(newTail.nextOffset(), partial.nextOffset(), "Partial response keeps the cursor");
        equal(0, partial.entries().size(), "Partial response is not rendered");
        Files.writeString(child, "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        var complete = CodexTranscriptReader.parseFrom(child, partial.nextOffset(), false);
        equal(List.of("Still updating"), complete.entries().stream().map(e -> e.text()).toList(),
                "Updates continue after the switch");
        equal(0, CodexTranscriptReader.parseFrom(child, complete.nextOffset(), false).entries().size(),
                "The same update is not consumed twice");

        Path grandchild = rollout(home, grandchildId, childId, cwd);
        Path last = rollout(home, lastId, grandchildId, cwd);
        discovered(grandchild, grandchildId, follower.findFork(childId),
                "Rapid repeated edits follow the direct child first");
        discovered(last, lastId, follower.findFork(grandchildId),
                "The next descendant remains available after the handoff");
    }

    private static void resumedSessionIgnoresHistoricalForks() throws Exception {
        Path home = fixtureRoot.resolve("resume");
        Path cwd = fixtureRoot.resolve("work");
        String parentId = id(10), oldChildId = id(11), otherParentId = id(12);
        rollout(home, parentId, null, cwd);
        Path oldChild = rollout(home, oldChildId, parentId, cwd);
        rollout(home, otherParentId, null, cwd);
        var before = CodexTranscriptReader.snapshotRecent(home);
        CodexSessionFollower first = new CodexSessionFollower(home, before, cwd);
        CodexSessionFollower second = new CodexSessionFollower(home, before, cwd);
        before.clear(); // the constructor must own its baseline
        append(oldChild, message("assistant", "An older fork becomes active elsewhere"));
        equal(null, first.findFork(parentId), "Resuming keeps the requested historical branch");

        Path otherChild = rollout(home, id(13), otherParentId, cwd);
        rollout(home, id(14), null, cwd); // a newer unrelated CLI session
        equal(null, first.findFork(parentId), "Another frame in the same cwd cannot take over");
        discovered(otherChild, id(13), second.findFork(otherParentId),
                "The other frame follows its own child");
        Path child = rollout(home, id(15), parentId, Path.of(cwd.toString().toUpperCase()));
        discovered(child, id(15), first.findFork(parentId),
                "A resumed session follows a later edit, with Windows cwd casing");
        equal(null, second.findFork(id(13)), "The first frame's fork is unrelated to the second");
    }

    private static void partialMetadataIsRetried() throws Exception {
        Path home = fixtureRoot.resolve("partial");
        Path cwd = fixtureRoot.resolve("work");
        String parentId = id(20), childId = id(21);
        rollout(home, parentId, null, cwd);
        CodexSessionFollower follower = follower(home, cwd);
        Path child = rolloutPath(home, childId);
        Files.writeString(child, "", StandardCharsets.UTF_8);
        equal(null, follower.findFork(parentId), "Empty new file is retried");
        String header = JSON.writeValueAsString(envelope("session_meta", metadata(childId, parentId, cwd)));
        int half = header.length() / 2;
        Files.writeString(child, header.substring(0, half), StandardCharsets.UTF_8);
        equal(null, follower.findFork(parentId), "Half-written metadata does not kill discovery");
        Files.writeString(child, header.substring(half) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);
        discovered(child, childId, follower.findFork(parentId), "Completed metadata is discovered later");
    }

    private static void ambiguousSiblingsAreNotGuessed() throws Exception {
        Path home = fixtureRoot.resolve("ambiguous");
        Path cwd = fixtureRoot.resolve("work");
        String parentId = id(30), firstId = id(31), secondId = id(32), lastId = id(33);
        rollout(home, parentId, null, cwd);
        CodexSessionFollower follower = follower(home, cwd);
        Path first = rollout(home, firstId, parentId, cwd);
        rollout(home, secondId, parentId, cwd);
        Path last = rollout(home, lastId, firstId, cwd);
        equal(null, follower.findFork(parentId), "Multiple siblings do not select the newest");
        equal(null, follower.findFork(parentId), "An ambiguous scan stays unresolved");
        follower.ignore(secondId);
        discovered(first, firstId, follower.findFork(parentId), "A claimed thread can be excluded");
        discovered(last, lastId, follower.findFork(firstId), "Descendants survive earlier scans");
    }

    private static void unrelatedAndInvalidMetadataAreIgnored() throws Exception {
        Path home = fixtureRoot.resolve("invalid");
        Path cwd = fixtureRoot.resolve("work");
        String parentId = id(40);
        rollout(home, parentId, null, cwd);
        CodexSessionFollower follower = follower(home, cwd);
        rollout(home, id(41), parentId, fixtureRoot.resolve("other-work"));
        writeMetadata(rolloutPath(home, id(42)), metadata(id(42), parentId, cwd).put("source", "exec"));
        writeMetadata(rolloutPath(home, id(43)), metadata(id(43), parentId, cwd).put("source", "vscode"));
        ObjectNode agent = metadata(id(44), parentId, cwd);
        ObjectNode source = JSON.createObjectNode();
        source.putObject("subagent").put("parent_thread_id", parentId);
        agent.set("source", source);
        writeMetadata(rolloutPath(home, id(44)), agent);
        writeMetadata(rolloutPath(home, id(45)), metadata(id(45), parentId, cwd)
                .put("parent_thread_id", parentId));
        writeMetadata(rolloutPath(home, id(46)), metadata(id(46), parentId, cwd).put("cwd", ""));
        writeMetadata(rolloutPath(home, id(47)), metadata(id(47), parentId, cwd)
                .put("cwd", String.valueOf((char) 0)));
        writeMetadata(rolloutPath(home, id(48)), metadata(id(49), parentId, cwd));
        writeMetadata(rolloutPath(home, id(50)), metadata(id(50), id(50), cwd));
        rollout(home, id(51), null, cwd);
        equal(null, follower.findFork(null), "Unknown initial id cannot follow a fork");
        equal(null, follower.findFork(parentId), "Only a matching, valid CLI child can redirect");
        Path valid = rollout(home, id(52), parentId, cwd);
        discovered(valid, id(52), follower.findFork(parentId), "Ignored records do not block later forks");
        follower.ignore(id(52));
        equal(null, follower.findFork(parentId), "A claim rejection is remembered");
    }

    private static CodexSessionFollower follower(Path home, Path cwd) {
        return new CodexSessionFollower(home, CodexTranscriptReader.snapshotRecent(home), cwd);
    }

    private static String id(int n) {
        return String.format("00000000-0000-4000-8000-%012d", n);
    }

    private static Path rolloutPath(Path home, String id) throws Exception {
        LocalDate today = LocalDate.now();
        Path day = home.resolve("sessions").resolve(String.format("%04d", today.getYear()))
                .resolve(String.format("%02d", today.getMonthValue()))
                .resolve(String.format("%02d", today.getDayOfMonth()));
        Files.createDirectories(day);
        return day.resolve("rollout-" + today + "T12-00-00-" + id + ".jsonl");
    }

    private static ObjectNode metadata(String id, String parentId, Path cwd) {
        ObjectNode meta = JSON.createObjectNode().put("id", id).put("cwd", cwd.toString())
                .put("source", "cli").put("cli_version", "fixture").put("timestamp", TIMESTAMP);
        if (parentId != null) meta.put("forked_from_id", parentId);
        return meta;
    }

    private static Path rollout(Path home, String id, String parentId, Path cwd) throws Exception {
        Path file = rolloutPath(home, id);
        writeMetadata(file, metadata(id, parentId, cwd));
        return file;
    }

    private static void writeMetadata(Path file, ObjectNode meta) throws Exception {
        Files.writeString(file, JSON.writeValueAsString(envelope("session_meta", meta)) + "\n",
                StandardCharsets.UTF_8);
    }

    private static ObjectNode envelope(String type, JsonNode payload) {
        ObjectNode value = JSON.createObjectNode().put("timestamp", TIMESTAMP).put("type", type);
        value.set("payload", payload);
        return value;
    }

    private static ObjectNode message(String role, String text) {
        ObjectNode payload = JSON.createObjectNode().put("type", "message").put("role", role);
        payload.putArray("content").addObject().put("type", "user".equals(role) ? "input_text" : "output_text")
                .put("text", text);
        return envelope("response_item", payload);
    }

    private static void append(Path file, JsonNode line) throws Exception {
        Files.writeString(file, JSON.writeValueAsString(line) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);
    }

    private static void discovered(Path file, String id, Discovered actual, String message) {
        equal(file, actual == null ? null : actual.file(), message + " (path)");
        equal(id, actual == null ? null : actual.sessionId(), message + " (id)");
    }

    private static void equal(Object expected, Object actual, String message) {
        checks++;
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + ": expected " + expected + ", got " + actual);
        }
    }
}
