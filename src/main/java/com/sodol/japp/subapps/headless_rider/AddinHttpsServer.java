package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.invoke.MethodHandles;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Map;

/**
 * HTTPS server that hosts the Word add-in static files and exposes
 * API endpoints for the add-in to communicate with HR sessions.
 */
public class AddinHttpsServer {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper mapper = new ObjectMapper();

    private static final String KEYSTORE_FILE = "addin_keystore.p12";
    private static final String KEYSTORE_PASSWORD = "headlessrider";
    private static final String KEY_ALIAS = "localhost";

    private static final Map<String, String> CONTENT_TYPES = Map.of(
            "html", "text/html; charset=utf-8",
            "js", "application/javascript; charset=utf-8",
            "css", "text/css; charset=utf-8",
            "png", "image/png",
            "ico", "image/x-icon",
            "json", "application/json; charset=utf-8"
    );

    private final HeadlessRiderSubapp subapp;
    private final int port;
    private final Path staticDir;
    private final Path keystorePath;
    private HttpsServer server;

    public AddinHttpsServer(HeadlessRiderSubapp subapp, int port, Path staticDir, Path keystorePath) {
        this.subapp = subapp;
        this.port = port;
        this.staticDir = staticDir;
        this.keystorePath = keystorePath;
    }

    public void start() throws Exception {
        KeyStore keyStore = loadKeyStore();

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, KEYSTORE_PASSWORD.toCharArray());

        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(kmf.getKeyManagers(), null, new SecureRandom());

        server = HttpsServer.create(new InetSocketAddress(port), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(sslContext));

        server.createContext("/api/sessions", this::handleSessions);
        server.createContext("/api/send", this::handleSend);
        server.createContext("/api/new-from-selection", this::handleNewFromSelection);
        server.createContext("/", this::handleStatic);

        server.start();
        log.info("Add-in HTTPS server started on port {}", port);
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
            log.info("Add-in HTTPS server stopped");
        }
    }

    // --- API handlers ---

    private void handleSessions(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, "Method not allowed");
            return;
        }

        setCorsHeaders(exchange);

        ArrayNode sessions = mapper.createArrayNode();
        for (Map.Entry<String, HeadlessRiderFrame> entry : subapp.getOpenFrames().entrySet()) {
            ObjectNode s = mapper.createObjectNode();
            s.put("sessionId", entry.getKey());
            s.put("name", entry.getValue().getChatName());
            sessions.add(s);
        }

        sendJsonResponse(exchange, 200, sessions);
    }

    private void handleSend(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equals(exchange.getRequestMethod())) {
            setCorsHeaders(exchange);
            sendResponse(exchange, 204, "");
            return;
        }

        if (!"POST".equals(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, "Method not allowed");
            return;
        }

        setCorsHeaders(exchange);

        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode request;
        try {
            request = mapper.readTree(body);
        } catch (Exception e) {
            sendResponse(exchange, 400, "Invalid JSON");
            return;
        }

        String sessionId = request.has("sessionId") && !request.get("sessionId").isNull()
                ? request.get("sessionId").asText() : null;
        String documentText = request.path("documentText").asText(null);
        String selection = request.path("selection").asText(null);
        String fileName = request.path("fileName").asText("unknown");

        // Build the message to send to CC
        StringBuilder prompt = new StringBuilder();
        prompt.append("Content from Word document: ").append(fileName).append("\n\n");

        if (selection != null && !selection.isEmpty()) {
            prompt.append("## Selected Content (OOXML)\n\n").append(selection).append("\n\n");
        }

        if (documentText != null && !documentText.isEmpty()) {
            prompt.append("## Full Document (OOXML)\n\n").append(documentText);
        }

        String message = prompt.toString().trim();
        if (message.isEmpty()) {
            sendResponse(exchange, 400, "No content provided");
            return;
        }

        // Route to session on the SWT thread
        subapp.getApp().getDisplay().asyncExec(() -> {
            try {
                if (sessionId != null) {
                    // Join existing session
                    subapp.sendToSession(sessionId, message);
                } else {
                    // Create new session
                    subapp.createNewAndSend(message);
                }
            } catch (Exception e) {
                log.error("Failed to send to session", e);
            }
        });

        ObjectNode response = mapper.createObjectNode();
        response.put("ok", true);
        sendJsonResponse(exchange, 200, response);
    }

    private void handleNewFromSelection(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equals(exchange.getRequestMethod())) {
            setCorsHeaders(exchange);
            sendResponse(exchange, 204, "");
            return;
        }

        if (!"POST".equals(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, "Method not allowed");
            return;
        }

        setCorsHeaders(exchange);

        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode request;
        try {
            request = mapper.readTree(body);
        } catch (Exception e) {
            sendResponse(exchange, 400, "Invalid JSON");
            return;
        }

        String selection = request.path("selection").asText(null);
        if (selection == null || selection.trim().isEmpty()) {
            sendResponse(exchange, 400, "No selection provided");
            return;
        }

        String instruction = request.path("instruction").asText(null);
        boolean send = request.path("send").asBoolean(false);

        // Compose message
        String message;
        String chatName;
        if (instruction != null && !instruction.isEmpty()) {
            message = instruction + "\n\n" + selection;
            // Chat name: instruction prefix + first words of selection
            String selPreview = selection.length() > 40 ? selection.substring(0, 40) + "..." : selection;
            chatName = instruction.split("[.!?]")[0].trim() + ": " + selPreview.split("\n")[0].trim();
            if (chatName.length() > 60) chatName = chatName.substring(0, 60);
        } else {
            message = selection;
            chatName = null; // derive from text
        }

        String finalMessage = message;
        String finalChatName = chatName;
        subapp.getApp().getDisplay().asyncExec(() -> {
            try {
                subapp.createNewWithInput(HeadlessRiderSubapp.DEFAULT_CHAT_DIR, finalMessage, finalChatName, send);
            } catch (Exception e) {
                log.error("Failed to create session from selection", e);
            }
        });

        ObjectNode response = mapper.createObjectNode();
        response.put("ok", true);
        sendJsonResponse(exchange, 200, response);
    }

    // --- Static file handler ---

    private void handleStatic(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, "Method not allowed");
            return;
        }

        String path = exchange.getRequestURI().getPath();
        if (path.equals("/")) {
            path = "/taskpane.html";
        }

        // Map URL paths to file paths within the add-in source
        Path filePath;
        if (path.startsWith("/assets/")) {
            filePath = staticDir.resolve("assets").resolve(path.substring("/assets/".length()));
        } else {
            // Files like /taskpane.html, /taskpane.js, /taskpane.css are in src/taskpane/
            // Files like /commands.html, /commands.js are in src/commands/
            String fileName = path.substring(1); // strip leading /
            if (fileName.startsWith("taskpane")) {
                filePath = staticDir.resolve("src/taskpane").resolve(fileName);
            } else if (fileName.startsWith("commands")) {
                filePath = staticDir.resolve("src/commands").resolve(fileName);
            } else {
                filePath = staticDir.resolve(fileName);
            }
        }

        // Security: ensure resolved path is within staticDir
        if (!filePath.normalize().startsWith(staticDir.normalize())) {
            sendResponse(exchange, 403, "Forbidden");
            return;
        }

        if (!Files.exists(filePath) || Files.isDirectory(filePath)) {
            sendResponse(exchange, 404, "Not found: " + path);
            return;
        }

        String ext = "";
        String name = filePath.getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            ext = name.substring(dot + 1);
        }

        String contentType = CONTENT_TYPES.getOrDefault(ext, "application/octet-stream");
        byte[] content = Files.readAllBytes(filePath);

        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(200, content.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(content);
        }
    }

    // --- Helpers ---

    private void setCorsHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
    }

    private void sendResponse(HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private void sendJsonResponse(HttpExchange exchange, int code, JsonNode node) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(node);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    // --- Certificate generation ---

    private KeyStore loadKeyStore() throws Exception {
        if (!Files.exists(keystorePath)) {
            throw new IllegalStateException(
                    "Keystore not found: " + keystorePath + "\n" +
                    "Generate it once with:\n" +
                    "keytool -genkeypair -alias localhost -keyalg RSA -keysize 2048 " +
                    "-storetype PKCS12 -keystore \"" + keystorePath + "\" " +
                    "-storepass " + KEYSTORE_PASSWORD + " -validity 3650 " +
                    "-dname \"CN=localhost, O=HeadlessRider, L=Local\" " +
                    "-ext san=dns:localhost");
        }

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var is = Files.newInputStream(keystorePath)) {
            ks.load(is, KEYSTORE_PASSWORD.toCharArray());
        }
        log.info("Loaded keystore from {}", keystorePath);
        return ks;
    }
}
