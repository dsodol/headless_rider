package com.sodol.ucai.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.codex.CodexConfig;
import com.sodol.ucai.qwen.QwenSettings;
import com.sodol.ucai.session.AgentType;
import com.sodol.ucai.session.SessionConfig;
import com.sodol.ucai.session.SessionDirectory;
import com.sodol.ucai.codex.CodexImports;
import com.sodol.ucai.codex.CodexStore;
import com.sodol.ucai.project.Project;
import com.sodol.ucai.project.ProjectCatalog;
import com.sodol.ucai.project.ProjectStore;
import com.sodol.ucai.project.PromptType;
import com.sodol.ucai.session.Session;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import static com.sodol.ucai.http.ApiJson.*;

/** Local headless access to the production stores and agent runtime. Never creates an SWT Display. */
public final class UcaiHttpServer implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final int MAX_BODY = 1024 * 1024;
    private final ProjectStore projects;
    private final CodexStore codex;
    private final Map<AgentType, SessionCommands> receipts = new java.util.EnumMap<>(AgentType.class);
    private final Path workingDirectory;
    private final com.sodol.ucai.session.AgentHomes homes;
    private final QwenSettings qwen;
    private final com.sodol.ucai.anthropic.AnthropicSettings anthropic;
    private final boolean claudeChannelServer;
    private final byte[] authorization;
    private final List<String> commandOverride;
    private final List<String> claudeCommandOverride;
    private final Map<UUID, ApiSession> agents = new LinkedHashMap<>();
    private final ExecutorService workers = Executors.newFixedThreadPool(8, threads("ucai-http"));
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private final HttpServer server;
    private final boolean readOnly;
    private boolean stopping;

    public UcaiHttpServer(ProjectStore projects, Path workingDirectory, int port, String token) throws Exception {
        this(projects, workingDirectory, port, token, null);
    }

    /** Command override is for local protocol fixtures only; it is never accepted over HTTP. */
    public UcaiHttpServer(ProjectStore projects, Path workingDirectory, int port, String token,
                          List<String> commandOverride) throws Exception {
        this(projects, workingDirectory, port, token, commandOverride, null);
    }

    public UcaiHttpServer(ProjectStore projects, Path workingDirectory, int port, String token,
                          List<String> commandOverride, List<String> claudeCommandOverride) throws Exception {
        this(projects, workingDirectory, port, token, commandOverride, claudeCommandOverride, null);
    }

    /** A null Qwen or Anthropic configuration loads the saved application endpoints and the default cloud storage directory. */
    public UcaiHttpServer(ProjectStore projects, Path workingDirectory, int port, String token,
                          List<String> commandOverride, List<String> claudeCommandOverride, QwenSettings qwen) throws Exception {
        this(projects, workingDirectory, port, token, commandOverride, claudeCommandOverride, qwen, null, false);
    }

    /** Read-only answers GETs and refuses every POST, so it never starts an agent. */
    public UcaiHttpServer(ProjectStore projects, Path workingDirectory, int port, String token,
                          List<String> commandOverride, List<String> claudeCommandOverride, QwenSettings qwen,
                          com.sodol.ucai.anthropic.AnthropicSettings anthropic, boolean readOnly) throws Exception {
        this.readOnly = readOnly;
        if (token == null || token.length() < 32 || !token.matches("[A-Za-z0-9_-]+"))
            throw new IllegalArgumentException("HTTP token must contain at least 32 URL-safe characters.");
        this.projects = projects;
        this.codex = new CodexStore(projects);
        this.workingDirectory = workingDirectory.toAbsolutePath().normalize();
        this.homes = com.sodol.ucai.session.AgentHomes.load(this.workingDirectory);
        this.qwen = qwen == null ? QwenSettings.load(this.workingDirectory) : qwen;
        this.anthropic = anthropic == null ? com.sodol.ucai.anthropic.AnthropicSettings.load(this.workingDirectory) : anthropic;
        this.claudeChannelServer = com.sodol.ucai.session.UcaiSavedOptions.claudeChannelServer(this.workingDirectory);
        this.authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        this.commandOverride = commandOverride == null ? null : List.copyOf(commandOverride);
        this.claudeCommandOverride = claudeCommandOverride == null ? null : List.copyOf(claudeCommandOverride);
        for (AgentType type : AgentType.values()) {
            SessionCommands commands = new SessionCommands(projects, type);
            commands.initialize();
            receipts.put(type, commands);
        }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 32);
        server.setExecutor(workers);
        server.createContext("/", new HttpHandler() {
            @Override public void handle(HttpExchange exchange) throws IOException { handleRequest(exchange); }
        });
    }

    public void start() { server.start(); }
    public String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1"; }
    public void awaitStop() throws InterruptedException { stopped.await(); }

    static ThreadFactory threads(final String name) {
        return new ThreadFactory() {
            @Override public Thread newThread(Runnable work) {
                Thread thread = new Thread(work, name);
                thread.setDaemon(true);
                return thread;
            }
        };
    }

    private void handleRequest(HttpExchange exchange) throws IOException {
        boolean shutdown = false;
        try {
            authenticate(exchange);
            String path = exchange.getRequestURI().getPath();
            if (!path.startsWith("/api/v1/")) throw new ApiError(404, "Endpoint does not exist.");
            if (!List.of("GET", "POST").contains(exchange.getRequestMethod()))
                throw new ApiError(405, "Use GET or POST.");
            if (readOnly && "POST".equals(exchange.getRequestMethod()))
                throw new ApiError(405, "HTTP API is read-only.");
            JsonNode body = "POST".equals(exchange.getRequestMethod()) ? body(exchange) : object();
            String route = path.substring("/api/v1/".length());
            if ("shutdown".equals(route)) {
                requirePost(exchange);
                fields(body);
                lifecycle.writeLock().lock();
                try { stopAgents(); shutdown = true; }
                finally { lifecycle.writeLock().unlock(); }
                reply(exchange, 200, object().put("stopped", true));
            } else {
                lifecycle.readLock().lock();
                try {
                    if (stopping) throw new ApiError(503, "HTTP server is stopping.");
                    Response response = route(exchange, route, body);
                    reply(exchange, response.status(), response.body());
                } finally { lifecycle.readLock().unlock(); }
            }
        } catch (ApiError error) {
            reply(exchange, error.status, object().put("error", error.getMessage()));
        } catch (com.sodol.ucai.codex.CodexHistory.Unavailable error) {
            log.warn("Native Codex history is unavailable: {}", error.getMessage());
            reply(exchange, 502, object().put("error", error.getMessage()));
        } catch (JsonProcessingException error) {
            reply(exchange, 400, object().put("error", "Invalid JSON fields or value types."));
        } catch (IllegalArgumentException error) {
            reply(exchange, 400, object().put("error", error.getMessage()));
        } catch (IllegalStateException error) {
            reply(exchange, 409, object().put("error", error.getMessage()));
        } catch (SQLException error) {
            log.warn("HTTP database operation failed (SQL state {})", error.getSQLState());
            reply(exchange, "23505".equals(error.getSQLState()) ? 409 : 503,
                    object().put("error", "Database operation failed. Refresh and inspect server logs."));
        } catch (Exception error) {
            log.error("HTTP operation failed", error);
            reply(exchange, 500, object().put("error", "Operation failed. Inspect server logs."));
        } finally {
            exchange.close();
            if (shutdown) stopHttp();
        }
    }

    private void authenticate(HttpExchange exchange) {
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (!("127.0.0.1:" + server.getAddress().getPort()).equals(host))
            throw new ApiError(403, "Use the server's literal loopback address.");
        if (exchange.getRequestHeaders().containsKey("Origin"))
            throw new ApiError(403, "Browser-origin requests are not accepted.");
        String supplied = exchange.getRequestHeaders().getFirst("Authorization");
        if (supplied == null || !MessageDigest.isEqual(authorization, supplied.getBytes(StandardCharsets.UTF_8))) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
            throw new ApiError(401, "Bearer token required.");
        }
    }

    private static JsonNode body(HttpExchange exchange) throws IOException {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.toLowerCase(java.util.Locale.ROOT).split(";")[0].trim().equals("application/json"))
            throw new ApiError(415, "Content-Type must be application/json.");
        byte[] bytes = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
        if (bytes.length > MAX_BODY) throw new ApiError(413, "JSON body exceeds 1 MiB.");
        JsonNode value = JSON.readTree(bytes);
        if (value == null || !value.isObject()) throw new ApiError(400, "Expected a JSON object.");
        return value;
    }

    private static void reply(HttpExchange exchange, int status, JsonNode value) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(value);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private Response route(HttpExchange exchange, String route, JsonNode body) throws Exception {
        boolean post = "POST".equals(exchange.getRequestMethod());
        String[] parts = route.split("/", -1);
        Map<String, String> query = query(exchange);
        if (route.equals("health")) {
            requireGet(exchange);
            // A health response also proves the configured database is reachable.
            projects.load();
            return ok(object().put("application", "UCAI").put("apiVersion", 1).put("database", "ready")
                    .put("schema", projects.schema()).put("workingDirectory", workingDirectory.toString()));
        }
        if (route.equals("projects")) {
            noQuery(query);
            if (!post) {
                ProjectCatalog catalog = projects.load();
                ObjectNode result = object();
                result.set("projects", JSON.valueToTree(catalog.projects.values()));
                return ok(result);
            }
            fields(body, "id", "name", "parentId", "description", "primaryDirectory", "nextSessionNumber", "defaults");
            Project draft = JSON.treeToValue(body, Project.class);
            projects.save(draft, Map.of());
            return new Response(201, project(draft.id));
        }
        if (parts.length >= 2 && parts[0].equals("projects")) {
            noQuery(query);
            UUID id = uuid(parts[1]);
            ProjectCatalog catalog = projects.load();
            Project current = catalog.projects.get(id);
            if (current == null) throw new ApiError(404, "Project does not exist.");
            if (parts.length == 2) {
                if (!post) return ok(project(id));
                fields(body, "revision", "name", "parentId", "description", "primaryDirectory",
                        "nextSessionNumber", "defaults", "systemPromptRenames", "initialPromptRenames");
                revision(body);
                ObjectNode changed = overlay(current, body);
                changed.remove("initialPromptRenames");
                changed.remove("systemPromptRenames");
                if (body.has("defaults")) changed.set("defaults", overlay(current.defaults, body.path("defaults")));
                java.util.Set<PromptType> repair = java.util.EnumSet.noneOf(PromptType.class);
                if (!body.path("defaults").has("systemPrompt") && !body.path("defaults").has("systemPromptSource")) repair.add(PromptType.SYSTEM);
                if (!body.path("defaults").has("initialPrompt") && !body.path("defaults").has("initialPromptSource")) repair.add(PromptType.INITIAL);
                projects.save(JSON.treeToValue(changed, Project.class), renames(body, "systemPromptRenames"),
                        renames(body, "initialPromptRenames"), repair);
                return ok(project(id));
            }
            requirePost(exchange);
            if (parts.length == 3 && parts[2].equals("archive")) {
                fields(body, "revision", "archived");
                projects.archive(id, revision(body), bool(body, "archived"));
                return ok(project(id));
            }
            if (parts.length == 3 && parts[2].equals("delete")) {
                fields(body, "revision");
                projects.delete(id, revision(body));
                return ok(object().put("deleted", id.toString()));
            }
        }
        if (route.equals("prompts/system") || route.equals("prompts/initial")) {
            PromptType type = route.endsWith("/system") ? PromptType.SYSTEM : PromptType.INITIAL;
            noQuery(query);
            if (post) {
                fields(body, "revision", "prompts", "renames");
                if (type == PromptType.SYSTEM) projects.saveSystemPrompts(strings(body.path("prompts")), renames(body, "renames"), revision(body));
                else projects.saveInitialPrompts(strings(body.path("prompts")), renames(body, "renames"), revision(body));
            }
            ProjectCatalog catalog = projects.load();
            ObjectNode result = object().put("revision", catalog.promptRevision);
            result.set("prompts", JSON.valueToTree(catalog.globalPrompts(type)));
            return ok(result);
        }
        if (route.equals("sessions")) {
            if (!post) {
                if (!query.keySet().isEmpty() && !query.keySet().equals(java.util.Set.of("projectId")))
                    throw new IllegalArgumentException("Only projectId is accepted.");
                UUID filter = query.containsKey("projectId") ? uuid(query.get("projectId")) : null;
                List<Session> result = new ArrayList<>();
                for (Session session : codex.sessions().list())
                    if (filter == null || filter.equals(session.projectId())) result.add(session);
                ObjectNode value = object();
                value.set("sessions", JSON.valueToTree(result));
                return ok(value);
            }
            noQuery(query);
            fields(body, "projectId", "name", "ai", "agentType", "workingDirectory", "config");
            AgentType type = AgentType.select(body.has("ai") ? text(body, "ai") : null,
                    body.has("agentType") ? text(body, "agentType") : null);
            UUID projectId = uuid(text(body, "projectId"));
            ProjectCatalog catalog = projects.load();
            Project project = catalog.projects.get(projectId);
            if (project == null) throw new ApiError(404, "Project does not exist.");
            String cwd = SessionDirectory.require(body.has("workingDirectory")
                    ? text(body, "workingDirectory") : project.primaryDirectory).toString();
            SessionConfig config = type.defaults(catalog, projectId);
            if (body.has("config")) config = JSON.treeToValue(overlay(config, body.path("config")), type.configClass);
            config.validate();
            UUID id = type.create(projects, catalog, projectId, text(body, "name"), cwd, config);
            return new Response(201, JSON.valueToTree(type.load(projects, id)));
        }
        if (route.equals("codex/threads/list")) {
            requirePost(exchange);
            noQuery(query);
            fields(body, "cursor", "limit", "searchTerm", "archived", "includeSubagents");
            int limit = 50;
            if (body.has("limit")) {
                if (!body.path("limit").isIntegralNumber() || !body.path("limit").canConvertToInt())
                    throw new IllegalArgumentException("limit must be an integer from 1 to 100.");
                limit = body.path("limit").intValue();
            }
            if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit must be from 1 to 100.");
            return ok(new CodexImports(projects, workingDirectory, commandOverride, homes).list(
                    body.hasNonNull("cursor") ? text(body, "cursor") : null, limit,
                    body.hasNonNull("searchTerm") ? text(body, "searchTerm") : null,
                    body.has("archived") && bool(body, "archived"),
                    body.has("includeSubagents") && bool(body, "includeSubagents")));
        }
        if (route.equals("codex/threads/read")) {
            requirePost(exchange);
            noQuery(query);
            fields(body, "threadId");
            ObjectNode result = object();
            result.set("thread", new CodexImports(projects, workingDirectory, commandOverride, homes).read(text(body, "threadId")));
            return ok(result);
        }
        if (route.equals("sessions/import-codex")) {
            requirePost(exchange);
            noQuery(query);
            fields(body, "projectId", "threadId", "name", "workingDirectory", "config");
            UUID projectId = uuid(text(body, "projectId"));
            ProjectCatalog catalog = projects.load();
            if (!catalog.projects.containsKey(projectId)) throw new ApiError(404, "Project does not exist.");
            CodexConfig config = CodexConfig.from(catalog, projectId);
            if (body.has("config")) config = JSON.treeToValue(overlay(config, body.path("config")), CodexConfig.class);
            CodexStore.Imported imported = new CodexImports(projects, workingDirectory, commandOverride, homes).importThread(
                    catalog, projectId, text(body, "threadId"),
                    body.hasNonNull("name") ? text(body, "name") : null,
                    body.hasNonNull("workingDirectory") ? text(body, "workingDirectory") : null, config);
            ObjectNode result = JSON.valueToTree(codex.load(imported.sessionId()));
            result.put("imported", imported.imported());
            return new Response(imported.imported() ? 201 : 200, result);
        }
        if (parts.length >= 2 && parts[0].equals("sessions")) {
            UUID id = uuid(parts[1]);
            Session metadata = null;
            for (Session session : codex.sessions().list()) if (session.id().equals(id)) { metadata = session; break; }
            if (metadata == null) throw new ApiError(404, "Session does not exist.");
            AgentType type = AgentType.of(metadata);
            SessionCommands commands = receipts.get(type);
            if (parts.length == 2) {
                requireGet(exchange);
                noQuery(query);
                return ok(JSON.valueToTree(type.load(projects, id)));
            }
            if (parts.length == 3 && parts[2].equals("events")) {
                requireGet(exchange);
                if (!java.util.Set.of("after", "limit").containsAll(query.keySet()))
                    throw new IllegalArgumentException("Only after and limit are accepted.");
                long after = Long.parseLong(query.getOrDefault("after", "0"));
                int limit = Integer.parseInt(query.getOrDefault("limit", "200"));
                if (after < 0 || limit < 1 || limit > 1000) throw new IllegalArgumentException("Invalid event cursor or limit.");
                JsonNode events = JSON.valueToTree(type.events(projects, id, after, limit));
                ObjectNode result = object().put("nextCursor", events.isEmpty() ? after : events.get(events.size() - 1).path("sequence").asLong())
                        .put("hasMore", events.size() == limit);
                result.set("events", events);
                return ok(result);
            }
            noQuery(query);
            if (parts.length == 3 && parts[2].equals("runtime")) {
                requireGet(exchange);
                synchronized (agents) {
                    ApiSession agent = agents.get(id);
                    return ok(agent == null ? object().put("open", false).put("writable", false)
                            .put("active", false).put("status", "Closed").set("requests", JSON.createArrayNode()) : agent.snapshot());
                }
            }
            if (parts.length == 4 && parts[2].equals("commands")) {
                requireGet(exchange);
                return ok(commands.get(id, uuid(parts[3])));
            }
            requirePost(exchange);
            if (parts.length == 3 && parts[2].equals("commands")) {
                UUID commandId = body.has("id") ? uuid(text(body, "id")) : UUID.randomUUID();
                ObjectNode request = (ObjectNode) body.deepCopy();
                request.remove("id");
                validateCommand(request, commandId, body.has("id"), type);
                ApiSession agent;
                synchronized (agents) {
                    agent = agents.get(id);
                    if (agent == null) {
                        List<String> override = switch (type) {
                            case CODEX -> commandOverride;
                            // The terminal agent has no launcher to override: the CLI runs in the UI.
                            case CODEX_TERMINAL, QWEN, ANTHROPIC -> null;
                            case CLAUDE -> claudeCommandOverride;
                        };
                        agent = new ApiSession(id, projects, type, commands, override, homes, qwen, anthropic, claudeChannelServer);
                        agents.put(id, agent);
                    }
                }
                agent.enqueue(commandId, request);
                return new Response(202, commands.get(id, commandId));
            }
            if (parts.length == 3 && parts[2].equals("delete")) {
                fields(body, "revision");
                long expectedRevision = revision(body);
                synchronized (agents) {
                    ApiSession agent = agents.get(id);
                    if (agent == null) codex.sessions().delete(id, expectedRevision);
                    else {
                        agent.delete(expectedRevision);
                        agents.remove(id);
                    }
                }
                return ok(object().put("deleted", id.toString()));
            }
            if (parts.length == 3 && parts[2].equals("rename")) {
                fields(body, "revision", "name");
                codex.sessions().rename(id, revision(body), text(body, "name"));
                return ok(JSON.valueToTree(type.load(projects, id)));
            }
            if (parts.length == 3 && parts[2].equals("archive")) {
                fields(body, "revision", "archived");
                codex.sessions().archive(id, revision(body), bool(body, "archived"));
                return ok(JSON.valueToTree(type.load(projects, id)));
            }
        }
        throw new ApiError(404, "Endpoint does not exist.");
    }

    private ObjectNode project(UUID id) throws Exception {
        ProjectCatalog catalog = projects.load();
        ObjectNode result = object().put("effectiveArchived", catalog.isArchived(id));
        result.set("project", JSON.valueToTree(catalog.projects.get(id)));
        result.set("effectiveDefaults", JSON.valueToTree(catalog.effective(id)));
        result.set("availableSystemPrompts", JSON.valueToTree(catalog.availablePrompts(id, PromptType.SYSTEM).values()));
        result.set("availableInitialPrompts", JSON.valueToTree(catalog.availablePrompts(id, PromptType.INITIAL).values()));
        return result;
    }

    private static Map<String, String> renames(JsonNode body, String name) {
        return body.has(name) ? strings(body.path(name)) : Map.of();
    }

    private static void validateCommand(ObjectNode request, UUID id, boolean hasId, AgentType type) throws Exception {
        String action = text(request, "action");
        switch (action) {
            case "connect", "interrupt", "close", "models" -> fields(request, "action");
            case "send" -> {
                fields(request, "action", "text", "files");
                if (!hasId) throw new IllegalArgumentException("Send requires a client-generated command id (UUID).");
                String text = text(request, "text");
                paths(request.path("files"), false);
                if (text.isBlank() && request.path("files").isEmpty())
                    throw new IllegalArgumentException("Enter text or attach a file.");
                request.put("submissionId", id.toString());
            }
            case "channel" -> {
                fields(request, "action", "text");
                if (type != AgentType.CLAUDE) throw new IllegalArgumentException("Channels are available for Claude Code.");
                if (!hasId || text(request, "text").isBlank()) throw new IllegalArgumentException("Channel push requires text and a client-generated command id.");
            }
            case "answer" -> {
                fields(request, "action", "requestId", "response");
                if (!request.path("requestId").isTextual() && !request.path("requestId").isIntegralNumber())
                    throw new IllegalArgumentException("requestId must preserve the server's string or integer ID.");
                if (!request.path("response").isObject()) throw new IllegalArgumentException("response must be an object.");
            }
            case "model" -> {
                fields(request, "action", "model", "effort");
                if (request.has("model") && !request.path("model").isTextual())
                    throw new IllegalArgumentException("model must be a string.");
                if (request.has("effort") && !request.path("effort").isTextual())
                    throw new IllegalArgumentException("effort must be a string.");
            }
            case "configure" -> {
                fields(request, "action", "revision", "config");
                revision(request);
                SessionConfig config = type.emptyConfig();
                JSON.treeToValue(overlay(config, request.path("config")), type.configClass).validate();
            }
            case "draft" -> {
                fields(request, "action", "draft");
                fields(request.path("draft"), "text", "files");
                text(request.path("draft"), "text");
                paths(request.path("draft").path("files"), true);
            }
            default -> throw new IllegalArgumentException("Unknown command action: " + action);
        }
    }

    private static void paths(JsonNode paths, boolean required) {
        if (paths.isMissingNode() && !required) return;
        if (!paths.isArray()) throw new IllegalArgumentException("files must be an array of absolute paths.");
        if (paths.size() > 100) throw new IllegalArgumentException("Too many attached files.");
        for (JsonNode path : paths)
            if (!path.isTextual() || !Path.of(path.textValue()).isAbsolute())
                throw new IllegalArgumentException("files must contain absolute paths.");
    }

    private static void validateConfig(CodexConfig config) {
        config.validate();
    }

    private static Map<String, String> query(HttpExchange exchange) {
        Map<String, String> result = new HashMap<>();
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isEmpty()) return result;
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            String name = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            String value = parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
            if (result.put(name, value) != null) throw new IllegalArgumentException("Duplicate query parameter.");
        }
        return result;
    }

    private static void noQuery(Map<String, String> query) {
        if (!query.isEmpty()) throw new IllegalArgumentException("This endpoint does not accept query parameters.");
    }
    private static void requireGet(HttpExchange exchange) {
        if (!exchange.getRequestMethod().equals("GET")) throw new ApiError(405, "Use GET.");
    }
    private static void requirePost(HttpExchange exchange) {
        if (!exchange.getRequestMethod().equals("POST")) throw new ApiError(405, "Use POST.");
    }
    private record Response(int status, JsonNode body) { }
    private static Response ok(JsonNode value) { return new Response(200, value); }
    static final class ApiError extends RuntimeException {
        final int status;
        ApiError(int status, String message) { super(message); this.status = status; }
    }

    private void stopAgents() throws Exception {
        stopping = true;
        List<CompletableFuture<Void>> pending = new ArrayList<>();
        synchronized (agents) { for (ApiSession agent : agents.values()) pending.add(agent.stop()); }
        try { CompletableFuture.allOf(pending.toArray(new CompletableFuture<?>[0])).get(95, TimeUnit.SECONDS); }
        catch (Exception error) {
            synchronized (agents) { for (ApiSession agent : agents.values()) agent.resumeCommands(); }
            stopping = false;
            throw new IllegalStateException("Sessions could not close. Pending events retained; retry shutdown.", error);
        }
        synchronized (agents) { for (ApiSession agent : agents.values()) agent.finishStop(); }
    }

    private void stopHttp() {
        server.stop(1);
        workers.shutdown();
        stopped.countDown();
    }

    @Override public void close() throws Exception {
        lifecycle.writeLock().lock();
        try {
            if (stopped.getCount() == 0) return;
            stopAgents();
            stopHttp();
        } finally { lifecycle.writeLock().unlock(); }
    }
}
