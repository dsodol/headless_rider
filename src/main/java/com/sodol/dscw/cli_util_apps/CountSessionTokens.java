package com.sodol.dscw.cli_util_apps;

import ch.qos.logback.classic.Level;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.dscw.cli_util_apps.SessionTokenCounter.MsgEntry;
import com.sodol.infra.AppLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * CLI: counts tokens for a HeadlessRider session via Anthropic count_tokens.
 *
 * Args:
 *   --wd <project root>   (required for AppLogger)
 *   --session <path>      (required)
 *   --apikey <key>        (optional; falls back to ~/.japp/.claude_api_key)
 *   --model <id>          (optional; default claude-opus-4-5)
 *   --max-itemized <n>    (optional; per-message itemization cap, default all)
 */
public class CountSessionTokens {

    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper M = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        Path wd = Path.of(System.getProperty("user.dir"));
        for (int i = 0; i < args.length - 1; i++) {
            if ("--wd".equals(args[i])) wd = Path.of(args[i + 1]);
        }
        AppLogger.initializeWithConsole(wd, CountSessionTokens.class, Level.INFO);
        log.info("PID: {}", ProcessHandle.current().pid());
        log.info("Args: {}", String.join(" ", args));

        Path sessionFile = null;
        String apiKey = null;
        String model = SessionTokenCounter.DEFAULT_MODEL;
        int maxItemized = Integer.MAX_VALUE;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--session" -> sessionFile = Path.of(args[++i]);
                case "--apikey" -> apiKey = args[++i];
                case "--model" -> model = args[++i];
                case "--max-itemized" -> maxItemized = Integer.parseInt(args[++i]);
                case "--wd" -> i++;
            }
        }
        if (sessionFile == null) { log.error("Missing --session <path>"); return; }
        if (apiKey == null || apiKey.isBlank()) apiKey = SessionTokenCounter.loadApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            log.error("No API key (~/.japp/.claude_api_key missing or empty)");
            return;
        }
        log.info("Session file: {}", sessionFile);
        log.info("Model: {}", model);

        SessionTokenCounter.Result r = SessionTokenCounter.count(sessionFile, apiKey, model);
        if (!r.isSuccess()) {
            log.error("Counting failed: {}", r.error());
            return;
        }
        log.info("Chat: {} | messages: {}", r.chatName(), r.messageCount());
        log.info("=== TOTAL: {} input tokens ===", r.totalTokens());
        log.info("System prompt:    {} tokens", r.systemPromptTokens());
        log.info("User content:     {} tokens", r.userTokens());
        log.info("Assistant content:{} tokens", r.assistantTokens());

        if (maxItemized > 0) {
            log.info("");
            log.info("=== PER-MESSAGE TOKEN COUNTS ===");
            itemize(sessionFile, apiKey, model, maxItemized);
        }
        log.info("Startup complete");
    }

    /** CLI-only: walk the session and count each coalesced message individually. */
    private static void itemize(Path sessionFile, String apiKey, String model, int maxItemized) throws Exception {
        List<String> lines = Files.readAllLines(sessionFile, StandardCharsets.UTF_8);
        List<MsgEntry> entries = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) continue;
            JsonNode node;
            try { node = M.readTree(line); } catch (Exception e) { continue; }
            String type = node.path("type").asText("");
            if (!"assistant".equals(type) && !"user".equals(type)) continue;
            JsonNode parent = node.path("parent_tool_use_id");
            if (!parent.isNull() && !parent.asText("").isEmpty()) continue;
            JsonNode content = node.path("message").path("content");
            if (!content.isArray()) continue;
            entries.add(new MsgEntry(type, SessionTokenCounter.deepCopyContent(content), i + 1));
        }
        // Coalesce.
        List<MsgEntry> coalesced = new ArrayList<>();
        for (MsgEntry e : entries) {
            if (!coalesced.isEmpty() && coalesced.get(coalesced.size() - 1).role().equals(e.role())) {
                e.content().forEach(coalesced.get(coalesced.size() - 1).content()::add);
            } else {
                coalesced.add(new MsgEntry(e.role(), SessionTokenCounter.deepCopyContent(e.content()), e.firstLine()));
            }
        }

        HttpClient http = HttpClient.newHttpClient();
        long stub = SessionTokenCounter.countTokens(http, apiKey, model, null, List.of(SessionTokenCounter.stubUser()));
        long sum = 0;
        int limit = Math.min(maxItemized, coalesced.size());
        for (int i = 0; i < limit; i++) {
            MsgEntry e = coalesced.get(i);
            List<MsgEntry> probe = new ArrayList<>();
            probe.add(e);
            if (!"user".equals(e.role())) probe.add(SessionTokenCounter.stubUser());
            long t = SessionTokenCounter.countTokens(http, apiKey, model, null, probe)
                    - (probe.size() == 2 ? stub : 0);
            sum += t;
            log.info("[{}] {} line={} tokens={}",
                    String.format("%3d", i),
                    String.format("%-9s", e.role()),
                    String.format("%-6d", e.firstLine()),
                    String.format("%-7d", t));
        }
        log.info("Sum of itemized counts: {}", sum);
    }
}
