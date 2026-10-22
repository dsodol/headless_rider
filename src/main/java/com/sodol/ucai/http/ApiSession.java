package com.sodol.ucai.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.session.SessionAgent;
import com.sodol.ucai.session.SessionConfig;
import com.sodol.ucai.session.SessionData;
import com.sodol.ucai.session.AgentType;
import com.sodol.ucai.project.ProjectStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import static com.sodol.ucai.http.ApiJson.*;

/** One HTTP owner's durable command queue around the same agent used by SessionChatFrame. */
final class ApiSession implements SessionAgent.Listener {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private final UUID id;
    private final ProjectStore store;
    private final AgentType type;
    private final SessionCommands commands;
    private final List<String> commandOverride;
    private final com.sodol.ucai.session.AgentHomes homes;
    private final com.sodol.ucai.qwen.QwenSettings qwen;
    private final com.sodol.ucai.anthropic.AnthropicSettings anthropic;
    private final boolean claudeChannelServer;
    private final ExecutorService work = Executors.newSingleThreadExecutor(UcaiHttpServer.threads("ucai-http-session"));
    private final ExecutorService interrupts = Executors.newSingleThreadExecutor(UcaiHttpServer.threads("ucai-http-interrupt"));
    private final Object nativeAdmission = new Object();
    private final java.util.concurrent.atomic.AtomicLong commandGeneration = new java.util.concurrent.atomic.AtomicLong();
    private volatile CompletableFuture<Void> interruptBarrier = CompletableFuture.completedFuture(null);
    private final Map<String, JsonNode> requests = new LinkedHashMap<>();
    private volatile SessionAgent agent;
    private String status = "Closed";
    private String failure;
    private volatile boolean writable;
    private int queued;
    private boolean stopping;
    private CompletableFuture<Void> stopResult;

    ApiSession(UUID id, ProjectStore store, AgentType type, SessionCommands commands, List<String> commandOverride,
               com.sodol.ucai.session.AgentHomes homes, com.sodol.ucai.qwen.QwenSettings qwen,
               com.sodol.ucai.anthropic.AnthropicSettings anthropic, boolean claudeChannelServer) {
        this.homes = homes;
        this.qwen = qwen;
        this.anthropic = anthropic;
        this.claudeChannelServer = claudeChannelServer;
        this.id = id;
        this.store = store;
        this.type = type;
        this.commands = commands;
        this.commandOverride = commandOverride;
    }

    synchronized void enqueue(final UUID commandId, final JsonNode request) throws Exception {
        final boolean interrupt = "interrupt".equals(request.path("action").asText());
        if (stopping || !interrupt && queued >= 64) throw new IllegalStateException("Session command queue is full or stopping.");
        if (!commands.accept(id, commandId, request)) return;
        queued++;
        final long stamp = interrupt ? commandGeneration.incrementAndGet() : commandGeneration.get();
        final CompletableFuture<Void> barrier = interrupt ? new CompletableFuture<>() : interruptBarrier;
        if (interrupt) interruptBarrier = barrier;
        (interrupt ? interrupts : work).execute(new Runnable() {
            @Override public void run() {
                try {
                    commands.update(id, commandId, "running", null, null);
                    if (!interrupt && List.of("connect", "send", "models", "channel").contains(request.path("action").asText()))
                        barrier.get(30, TimeUnit.SECONDS);
                    JsonNode result = execute(request, stamp);
                    commands.update(id, commandId, "succeeded", result, null);
                } catch (Exception error) {
                    String message = message(error);
                    failure(message);
                    try { commands.update(id, commandId, "failed", null, message); }
                    catch (Exception storageError) {
                        log.error("Could not save HTTP command result for session {}", id, storageError);
                    }
                } finally {
                    if (interrupt) barrier.complete(null);
                    synchronized (ApiSession.this) { queued--; }
                }
            }
        });
    }

    private void ensureOpen() throws Exception {
        if (agent == null || agent.isClosed()) {
            synchronized (this) {
                agent = type.agent(store, id, this, commandOverride, homes, qwen, anthropic, () -> claudeChannelServer);
                failure = null;
                writable = false;
            }
        }
        if (!writable) agent.open().get(30, TimeUnit.SECONDS);
    }

    private JsonNode execute(JsonNode request, long stamp) throws Exception {
        String action = request.path("action").textValue();
        if ("close".equals(action)) { closeAgent(); return object().put("closed", true); }
        if ("interrupt".equals(action)) {
            CompletableFuture<Void> stopped;
            synchronized (nativeAdmission) {
                stopped = agent == null ? CompletableFuture.completedFuture(null) : agent.interrupt();
            }
            stopped.get(25, TimeUnit.SECONDS);
            return snapshot();
        }
        if (List.of("connect", "send", "models", "channel").contains(action)) checkGeneration(stamp);
        ensureOpen();
        switch (action) {
            case "connect" -> {
                CompletableFuture<Void> connected;
                synchronized (nativeAdmission) { checkGeneration(stamp); connected = agent.connect(); }
                connected.get(100, TimeUnit.SECONDS);
            }
            case "send" -> {
                List<Path> files = new ArrayList<>();
                for (JsonNode file : request.path("files")) files.add(Path.of(file.textValue()));
                CompletableFuture<Void> sent;
                synchronized (nativeAdmission) {
                    checkGeneration(stamp);
                    sent = agent.sendAsync(request.path("submissionId").textValue(), request.path("text").textValue(), files);
                }
                sent.get(160, TimeUnit.SECONDS);
            }
            case "channel" -> {
                CompletableFuture<Void> pushed;
                synchronized (nativeAdmission) {
                    checkGeneration(stamp);
                    pushed = agent.pushChannel(request.path("text").textValue());
                }
                pushed.get(30, TimeUnit.SECONDS);
            }
            case "answer" -> agent.answer(request.path("requestId"), request.path("response")).get(30, TimeUnit.SECONDS);
            case "model" -> agent.setModel(request.path("model").asText(""), request.path("effort").asText(""))
                    .get(60, TimeUnit.SECONDS);
            case "configure" -> {
                SessionConfig config = JSON.treeToValue(overlay(type.load(store, id).config(), request.path("config")), type.configClass);
                config.validate();
                agent.saveConfig(config, revision(request)).get(30, TimeUnit.SECONDS);
            }
            case "draft" -> {
                final CompletableFuture<Boolean> saved = new CompletableFuture<>();
                agent.saveDraft(request.path("draft"), new Consumer<Boolean>() {
                    @Override public void accept(Boolean value) { saved.complete(value); }
                });
                if (!saved.get(30, TimeUnit.SECONDS)) throw new IllegalStateException("Draft was not saved.");
            }
            case "models" -> {
                final CompletableFuture<JsonNode> models = new CompletableFuture<>();
                CompletableFuture<Void> listed;
                synchronized (nativeAdmission) {
                    checkGeneration(stamp);
                    listed = agent.models(new Consumer<JsonNode>() {
                        @Override public void accept(JsonNode value) { models.complete(value); }
                    });
                }
                listed.get(100, TimeUnit.SECONDS);
                return models.get(1, TimeUnit.SECONDS);
            }
            default -> throw new IllegalArgumentException("Unknown command action.");
        }
        return snapshot();
    }

    private void checkGeneration(long stamp) {
        if (stamp != commandGeneration.get())
            throw new java.util.concurrent.CancellationException("Interrupted before native submission");
    }

    private void closeAgent() throws Exception {
        if (agent == null || agent.isClosed()) return;
        final CompletableFuture<Boolean> closed = new CompletableFuture<>();
        agent.close(null, new Consumer<Boolean>() {
            @Override public void accept(Boolean value) { closed.complete(value); }
        });
        if (!closed.get(90, TimeUnit.SECONDS)) throw new IllegalStateException("Session could not close; pending events were retained.");
        synchronized (this) { writable = false; status = "Closed"; }
    }

    synchronized void delete(long revision) throws Exception {
        if (stopping || queued != 0 || agent != null && !agent.isClosed())
            throw new IllegalStateException("Close the session runtime and wait for queued commands before deleting it.");
        stopping = true;
        try {
            new com.sodol.ucai.session.SessionStore(store.database(), store.schema()).delete(id, revision);
            work.shutdown();
            interrupts.shutdown();
        } catch (Exception error) {
            stopping = false;
            throw error;
        }
    }

    synchronized CompletableFuture<Void> stop() {
        if (stopResult != null) return stopResult;
        stopping = true;
        final CompletableFuture<Void> result = new CompletableFuture<>();
        stopResult = result;
        work.execute(new Runnable() {
            @Override public void run() {
                try { closeAgent(); result.complete(null); }
                catch (Exception error) { result.completeExceptionally(error); }
            }
        });
        return result;
    }

    /** A different session may veto server shutdown after this session has already closed. */
    synchronized void resumeCommands() {
        stopping = false;
        stopResult = null;
    }

    synchronized void finishStop() { work.shutdown(); interrupts.shutdown(); }

    synchronized ObjectNode snapshot() {
        ObjectNode result = object().put("open", agent != null && !agent.isClosed())
                .put("writable", writable).put("active", agent != null && agent.isActive())
                .put("status", status).put("queuedCommands", queued);
        if (failure != null) result.put("lastError", failure);
        result.set("requests", JSON.valueToTree(new ArrayList<>(requests.values())));
        return result;
    }

    @Override public synchronized void loaded(SessionData data, boolean value) { writable = value; }
    @Override public synchronized void status(String value, boolean active) { status = value; }
    @Override public synchronized void request(JsonNode value) { requests.put(value.path("id").toString(), value.deepCopy()); }
    @Override public synchronized void resolved(JsonNode id) { requests.remove(id.toString()); }
    @Override public synchronized void sent(String submissionId) { failure = null; }
    @Override public synchronized void failure(String value) { failure = value; }
}
