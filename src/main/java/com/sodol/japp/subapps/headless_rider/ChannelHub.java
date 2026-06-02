package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * App-to-Claude-Code message hub for the channel feature.
 *
 * <p>The app enqueues messages per session via {@link #push}. The session's
 * {@code hr-channel} stdio MCP server (spawned by Claude Code) short-polls
 * {@code GET /<uuid>/channel}; {@link #handlerFor} drains the queue and returns
 * the pending messages as JSON. The channel server then forwards each as a
 * {@code notifications/claude/channel} so Claude Code surfaces it in-session.
 *
 * <p>Delivery is drain-on-read (at-most-once): this matches the fire-and-forget
 * semantics the Channels spec already assumes, and keeps the poll handler
 * non-blocking so it never holds a thread from the shared HTTP pool.
 */
public class ChannelHub {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A single app-to-CC message: free-form body plus tag attributes. */
    public record ChannelMessage(String content, Map<String, String> meta) {}

    private final Map<String, Queue<ChannelMessage>> queues = new ConcurrentHashMap<>();

    /** Enqueue a message for a session. Safe to call from any thread. */
    public void push(String sessionId, String content, Map<String, String> meta) {
        if (sessionId == null || content == null) return;
        Map<String, String> safeMeta = (meta != null) ? meta : Map.of();
        queues.computeIfAbsent(sessionId, k -> new ConcurrentLinkedQueue<>())
                .add(new ChannelMessage(content, safeMeta));
        log.debug("Channel push for session {} ({} chars queued)", sessionId, content.length());
    }

    /** Drop a session's queue when its session closes. */
    public void removeSession(String sessionId) {
        queues.remove(sessionId);
    }

    /**
     * The poll handler for one session. Non-blocking: drains whatever is queued
     * and returns {@code {"messages":[{"content":..,"meta":{..}}, ...]}} (possibly empty).
     */
    public HttpHandler handlerFor(String sessionId) {
        return ex -> handlePoll(ex, sessionId);
    }

    private void handlePoll(HttpExchange ex, String sessionId) throws IOException {
        try {
            if (!"GET".equals(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }

            ObjectNode root = JSON.createObjectNode();
            ArrayNode arr = root.putArray("messages");

            Queue<ChannelMessage> q = queues.get(sessionId);
            if (q != null) {
                ChannelMessage m;
                while ((m = q.poll()) != null) {
                    ObjectNode node = arr.addObject();
                    node.put("content", m.content());
                    ObjectNode metaNode = node.putObject("meta");
                    for (Map.Entry<String, String> e : m.meta().entrySet()) {
                        metaNode.put(e.getKey(), e.getValue());
                    }
                }
            }

            byte[] body = JSON.writeValueAsBytes(root);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
        } catch (Exception e) {
            log.error("Channel poll failed for session {}", sessionId, e);
            try { ex.sendResponseHeaders(500, -1); } catch (IOException ignored) {}
        } finally {
            ex.close();
        }
    }
}
