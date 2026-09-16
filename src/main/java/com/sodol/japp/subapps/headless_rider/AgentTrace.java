package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Optional, lossless process/stdio observations for the programmatic agent clients.
 * Callbacks are serialized on the emitting thread; consumers must enqueue without
 * blocking on protocol responses. Payloads belong in private session storage, not logs.
 */
public final class AgentTrace {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Consumer<JsonNode> sink;
    private final String runId = UUID.randomUUID().toString();
    private long sequence;
    private boolean exitReported;

    public AgentTrace(Consumer<JsonNode> sink) { this.sink = sink; }

    public synchronized long emit(String kind, ObjectNode fields) {
        long number = ++sequence;
        if (sink != null) {
            ObjectNode event = fields.deepCopy();
            event.put("kind", kind).put("runId", runId).put("number", number)
                    .put("time", Instant.now().toString());
            sink.accept(event);
        }
        return number;
    }

    public void launch(ProcessBuilder builder, List<String> arguments, Map<String, String> environment) {
        ObjectNode event = JSON.createObjectNode();
        event.set("arguments", JSON.valueToTree(arguments));
        event.set("processBuilderCommand", JSON.valueToTree(builder.command()));
        // Display only: the two arrays above retain exact token boundaries/quoting.
        event.put("commandLineDisplay", String.join(" ", builder.command()));
        event.put("directory", (builder.directory() == null ? new java.io.File(".") : builder.directory())
                .toPath().toAbsolutePath().normalize().toString());
        event.set("environmentOverrides", JSON.valueToTree(environment == null ? Map.of() : environment));
        event.put("environmentInherited", true);
        emit("launch", event);
    }

    public void started(Process process) {
        ObjectNode event = JSON.createObjectNode().put("pid", process.pid());
        ProcessHandle.Info info = process.info();
        if (info.command().isPresent()) event.put("executable", info.command().get());
        if (info.commandLine().isPresent()) event.put("commandLine", info.commandLine().get());
        if (info.arguments().isPresent()) event.set("osArguments", JSON.valueToTree(info.arguments().get()));
        emit("started", event);
    }

    public synchronized void exited(Process process) {
        if (exitReported || process == null || process.isAlive()) return;
        exitReported = true;
        emit("exit", JSON.createObjectNode().put("pid", process.pid()).put("code", process.exitValue()));
    }

    public void lifecycle(String kind) { emit(kind, JSON.createObjectNode()); }

    public void failure(String kind, Throwable error) {
        ObjectNode fields = JSON.createObjectNode().put("error", error.toString());
        java.io.StringWriter stack = new java.io.StringWriter();
        error.printStackTrace(new java.io.PrintWriter(stack));
        fields.put("stack", stack.toString());
        emit(kind, fields);
    }

    /** The attempt is recorded before writing; a separate receipt confirms pipe flush. */
    public long writing(String text) {
        return emit("stdin", JSON.createObjectNode().put("text", text).put("state", "attempt"));
    }

    public void written(long attempt) {
        emit("stdin_written", JSON.createObjectNode().put("attempt", attempt));
    }

    public void writeFailed(long attempt, Throwable error) {
        emit("stdin_failed", JSON.createObjectNode().put("attempt", attempt).put("error", error.toString()));
    }

    /**
     * Captures before parsing, including whitespace, terminators, blank/invalid lines.
     * Invalid UTF-8 and size-limit failures retain their observed bytes as base64.
     * A size-limit failure stops the client; it does not silently truncate a message.
     */
    public String readLine(InputStream input, int maxBytes, String stream) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int value;
        try {
            while ((value = input.read()) != -1) {
                bytes.write(value);
                if (value == '\n') break;
                if (bytes.size() > maxBytes) {
                    capture(stream, bytes.toByteArray(), false, true);
                    throw new IOException("Agent frame exceeds maxLineBytes=" + maxBytes);
                }
            }
        } catch (IOException error) {
            // Size-limit capture already contains the entire observed prefix.
            if (bytes.size() > 0 && bytes.size() <= maxBytes)
                capture(stream, bytes.toByteArray(), false, true);
            throw error;
        }
        if (bytes.size() == 0) return null;
        byte[] data = bytes.toByteArray();
        String text = capture(stream, data, value == '\n', false);
        int end = text.length();
        if (end > 0 && text.charAt(end - 1) == '\n') end--;
        if (end > 0 && text.charAt(end - 1) == '\r') end--;
        return text.substring(0, end);
    }

    private String capture(String stream, byte[] bytes, boolean completeLine, boolean partial) throws IOException {
        ObjectNode event = JSON.createObjectNode().put("completeLine", completeLine).put("partial", partial)
                .put("bytes", bytes.length);
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            // PostgreSQL jsonb cannot store a literal NUL; retain such streams as bytes.
            if (text.indexOf(0) >= 0) event.put("textEncoding", "base64");
            else event.put("text", text);
            if (partial || text.indexOf(0) >= 0) event.put("base64", Base64.getEncoder().encodeToString(bytes));
            emit(stream, event);
            return text;
        } catch (CharacterCodingException error) {
            event.put("base64", Base64.getEncoder().encodeToString(bytes)).put("encodingError", error.toString());
            emit(stream, event);
            throw error;
        }
    }
}
