package com.sodol.ucai.qwen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.invoke.MethodHandles;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** One OpenAI-compatible Qwen request. {@link #cancel()} aborts it from any thread. */
public final class QwenClient {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
    private final String baseUrl;
    private final String key;
    private volatile boolean cancelled;
    private volatile CompletableFuture<?> pending;
    private volatile InputStream body;
    /** Seconds without any streamed line before a request is abandoned as stalled. */
    public static final int IDLE_SECONDS = 180;
    private static final java.util.concurrent.ScheduledExecutorService WATCHDOG =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(new java.util.concurrent.ThreadFactory() {
                @Override public Thread newThread(Runnable work) {
                    Thread thread = new Thread(work, "ucai-qwen-stream-watchdog");
                    thread.setDaemon(true);
                    return thread;
                }
            });
    private volatile long lastActivity;
    private volatile boolean stalled;
    private volatile java.util.concurrent.ScheduledFuture<?> watchdog;

    public interface Listener {
        /** Response status line and the provider's request id, before any body is read. */
        void opened(int status, String requestId) throws Exception;
        void chunk(JsonNode chunk) throws Exception;
        /** Non-data SSE lines (comments, event names), kept for the Raw tab. */
        void other(String line) throws Exception;
    }

    public static final class ApiException extends IllegalStateException {
        public final int status;
        public final String body;
        ApiException(int status, String body) {
            super("Qwen API returned HTTP " + status + ": " + summary(body));
            this.status = status;
            this.body = body;
        }
        private static String summary(String body) {
            try {
                JsonNode value = JSON.readTree(body);
                JsonNode error = value.path("error");
                if (error.path("message").isTextual()) return error.path("message").asText() + " (" + error.path("code").asText() + ")";
                if (value.path("message").isTextual()) return value.path("message").asText();
            } catch (Exception ignored) { /* Not JSON; show the text. */ }
            return body.length() > 500 ? body.substring(0, 500) + "…" : body;
        }
    }

    public QwenClient(String baseUrl, String key) {
        this.baseUrl = baseUrl;
        this.key = key;
    }

    public boolean isCancelled() { return cancelled; }

    public void cancel() {
        cancelled = true;
        CompletableFuture<?> request = pending;
        if (request != null) request.cancel(true);
        InputStream stream = body;
        if (stream != null) {
            try { stream.close(); } catch (IOException error) { log.debug("Closing cancelled Qwen stream", error); }
        }
    }

    /** Streams chat-completion chunks until [DONE]; throws CancellationException after {@link #cancel()}. */
    public void stream(ObjectNode request, Listener listener) throws Exception {
        HttpRequest http = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                .timeout(Duration.ofSeconds(180))
                .header("Authorization", "Bearer " + key)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request), StandardCharsets.UTF_8))
                .build();
        HttpResponse<InputStream> response = await(HTTP.sendAsync(http, HttpResponse.BodyHandlers.ofInputStream()));
        body = response.body();
        try (InputStream stream = response.body()) {
            if (cancelled) throw new CancellationException("Stopped");
            String requestId = response.headers().firstValue("x-request-id").orElse(null);
            if (requestId == null) requestId = response.headers().firstValue("x-dashscope-request-id").orElse("");
            listener.opened(response.statusCode(), requestId);
            if (response.statusCode() != 200)
                throw new ApiException(response.statusCode(), new String(stream.readNBytes(65536), StandardCharsets.UTF_8));
            BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
            // HttpClient has no read timeout once headers arrive; a watchdog closes a silent stream.
            lastActivity = System.nanoTime();
            watchdog = WATCHDOG.scheduleWithFixedDelay(new Runnable() {
                @Override public void run() {
                    if (System.nanoTime() - lastActivity < TimeUnit.SECONDS.toNanos(IDLE_SECONDS)) return;
                    stalled = true;
                    try { stream.close(); } catch (IOException error) { log.debug("Closing stalled Qwen stream", error); }
                }
            }, 5, 5, TimeUnit.SECONDS);
            String line;
            while ((line = reader.readLine()) != null) {
                lastActivity = System.nanoTime();
                if (cancelled) throw new CancellationException("Stopped");
                if (line.isEmpty()) continue;
                if (!line.startsWith("data:")) { listener.other(line); continue; }
                String data = line.substring(5).strip();
                if ("[DONE]".equals(data)) return;
                listener.chunk(JSON.readTree(data));
            }
            if (cancelled) throw new CancellationException("Stopped");
            if (stalled) throw new IOException("Qwen sent no data for " + IDLE_SECONDS + " seconds; the request was abandoned.");
            throw new IOException("Qwen stream ended before [DONE].");
        } catch (IOException error) {
            if (cancelled) throw new CancellationException("Stopped");
            if (stalled) throw new IOException("Qwen sent no data for " + IDLE_SECONDS + " seconds; the request was abandoned.", error);
            throw error;
        } finally {
            body = null;
            java.util.concurrent.ScheduledFuture<?> timer = watchdog;
            if (timer != null) timer.cancel(false);
        }
    }

    /** GET relative to the base URL, e.g. "/models". */
    public JsonNode get(String path) throws Exception {
        HttpRequest http = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + key).GET().build();
        HttpResponse<String> response = await(HTTP.sendAsync(http, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)));
        if (response.statusCode() != 200) throw new ApiException(response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private <T> T await(CompletableFuture<T> future) throws Exception {
        pending = future;
        if (cancelled) future.cancel(true);
        try { return future.get(200, TimeUnit.SECONDS); }
        catch (CancellationException error) { throw new CancellationException("Stopped"); }
        catch (ExecutionException error) {
            if (cancelled) throw new CancellationException("Stopped");
            Throwable cause = error.getCause();
            if (cause instanceof Exception exception) throw exception;
            throw error;
        } finally { pending = null; }
    }
}
