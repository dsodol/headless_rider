package com.sodol.japp.cli_util_apps.test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.claude.NativeReadGate;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/** Non-UI checks for the image patterns that gate Claude's native Read tool. */
public class NativeReadGateChecks {
    private static int checks;

    public static void main(String[] args) {
        Path directory = Path.of("C:/work/project");
        NativeReadGate gate = new NativeReadGate(directory, List.of(
                "C:/work/project/temp/**/*.png",
                "C:\\shots\\*.{jpg,jpeg}",
                "D:/exact/one.gif"));

        equal(true, gate.allows("C:/work/project/temp/a.png"), "Directory itself with **/");
        equal(true, gate.allows("C:/work/project/temp/deep/er/a.png"), "Nested directories with **/");
        equal(true, gate.allows("C:\\work\\project\\temp\\A.PNG"), "Backslashes and case");
        equal(true, gate.allows("temp/a.png"), "Relative to the session directory");
        equal(true, gate.allows("./temp/../temp/a.png"), "Normalized relative path");
        equal(false, gate.allows("C:/work/project/a.png"), "Outside the pattern directory");
        equal(false, gate.allows("C:/work/project/temp/a.txt"), "Wrong extension");
        equal(false, gate.allows("C:/work/project/temp/a.pngx"), "Extension prefix is not a match");
        equal(false, gate.allows("C:/work/project/tempo/a.png"), "Directory name prefix is not a match");
        equal(true, gate.allows("C:/shots/x.jpg"), "Alternative one");
        equal(true, gate.allows("C:/shots/x.jpeg"), "Alternative two");
        equal(false, gate.allows("C:/shots/sub/x.jpg"), "Single star stays within one segment");
        equal(true, gate.allows("D:/exact/one.gif"), "Literal pattern");
        equal(false, gate.allows("D:/exact/one.gifs"), "Literal pattern is anchored");
        equal(false, gate.allows(null), "Null path");
        equal(false, gate.allows("  "), "Blank path");
        equal(false, gate.allows("C:/work/project/temp/<>.png"), "Invalid path characters");

        ObjectMapper json = new ObjectMapper();
        ObjectNode input = json.createObjectNode().put("tool_name", "Read");
        input.putObject("tool_input").put("file_path", "C:/work/project/temp/a.png");
        ObjectNode decision = gate.decide(input);
        equal("PreToolUse", decision.path("hookSpecificOutput").path("hookEventName").asText(), "Hook event name");
        equal("allow", decision.path("hookSpecificOutput").path("permissionDecision").asText(), "Image allowed");
        input.putObject("tool_input").put("file_path", "C:/work/project/src/Main.java");
        decision = gate.decide(input);
        equal("deny", decision.path("hookSpecificOutput").path("permissionDecision").asText(), "Source file refused");
        equal(true, decision.path("hookSpecificOutput").path("permissionDecisionReason").asText().contains("read_file"), "Refusal names the MCP tool");
        equal(0, gate.decide(json.createObjectNode().put("tool_name", "Edit")).size(), "Other tools get no decision");
        equal(0, gate.decide(null).size(), "Missing input gets no decision");

        equal("C:/shots/**/*." + NativeReadGate.IMAGE_EXTENSIONS, NativeReadGate.patternFor(Path.of("C:\\shots")), "Default directory pattern");
        equal(true, new NativeReadGate(directory, List.of(NativeReadGate.patternFor(Path.of("C:/shots")))).allows("C:/shots/a/b.webp"), "Default pattern matches");

        rejected("", "Blank pattern");
        rejected("temp/**/*.png", "Relative pattern");
        rejected("**/*.png", "Wildcard-only pattern");
        rejected("C:/shots/{a,b", "Unbalanced braces");
        equal("C:/shots/*.png", NativeReadGate.validate("C:/shots/*.png"), "Valid pattern returned as written");

        System.out.println("NativeReadGateChecks: " + checks + " checks passed");
    }

    private static void rejected(String pattern, String message) {
        checks++;
        try {
            new NativeReadGate(Path.of("C:/work"), List.of(pattern));
            throw new AssertionError(message + ": expected rejection of " + pattern);
        } catch (IllegalArgumentException expected) { /* rejected as required */ }
    }

    private static void equal(Object expected, Object actual, String message) {
        checks++;
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + ": expected " + expected + ", got " + actual);
        }
    }
}
