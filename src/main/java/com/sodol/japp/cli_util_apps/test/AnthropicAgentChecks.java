package com.sodol.japp.cli_util_apps.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sodol.ucai.anthropic.AnthropicAgent;
import com.sodol.ucai.anthropic.AnthropicConfig;
import com.sodol.ucai.anthropic.AnthropicTranscript;
import com.sodol.ucai.session.AgentModels;
import com.sodol.ucai.session.AgentType;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Non-UI, non-network checks for the Anthropic API agent: the stream accumulator fed the
 * documented event sequences, what a stopped reply sends back, the history rebuild that groups
 * tool results under their calls, the request options and the model catalogue parser.
 */
public class AnthropicAgentChecks {
    private static int checks;
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        accumulatorThinkingAndText();
        accumulatorToolUse();
        stoppedReply();
        rebuild();
        config();
        catalogue();
        equal("259.75 USD", AnthropicTranscript.resultText(JSON.readTree("\"259.75 USD\"")), "Result text from a string");
        equal("a\nb", AnthropicTranscript.resultText(JSON.readTree("[{\"type\":\"text\",\"text\":\"a\"},{\"type\":\"text\",\"text\":\"b\"}]")), "Result text from blocks");
        equal("", AnthropicTranscript.resultText(JSON.readTree("{}").path("content")), "Result text when absent");
        System.out.println("AnthropicAgentChecks: " + checks + " checks passed");
    }

    /** The streaming doc's thinking example: deltas, one signature, then the text block, then usage on message_delta. */
    private static void accumulatorThinkingAndText() throws Exception {
        AnthropicAgent.Accumulator reply = new AnthropicAgent.Accumulator();
        feed(reply, "message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_01\",\"role\":\"assistant\",\"model\":\"claude-opus-5-5\",\"content\":[],\"usage\":{\"input_tokens\":2679,\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":100,\"output_tokens\":3}}}");
        feed(reply, "content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"\"}}");
        feed(reply, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"1071 = 2 x 462 + 147\"}}");
        feed(reply, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"\\n462 = 3 x 147 + 21\"}}");
        feed(reply, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"EqQBCgIYAhIM\"}}");
        feed(reply, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
        feed(reply, "content_block_start", "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}");
        feed(reply, "ping", "{\"type\":\"ping\"}");
        feed(reply, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"The GCD is \"}}");
        feed(reply, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"21.\"}}");
        feed(reply, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":1}");
        feed(reply, "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":510}}");
        feed(reply, "message_stop", "{\"type\":\"message_stop\"}");
        ObjectNode message = reply.message(true);
        equal("assistant", message.path("role").asText(), "Role");
        equal(2, message.path("content").size(), "Two blocks");
        JsonNode thinking = message.path("content").get(0);
        equal("thinking", thinking.path("type").asText(), "Thinking block first");
        equal("1071 = 2 x 462 + 147\n462 = 3 x 147 + 21", thinking.path("thinking").asText(), "Thinking deltas joined");
        equal("EqQBCgIYAhIM", thinking.path("signature").asText(), "Signature kept for the round trip");
        equal("The GCD is 21.", message.path("content").get(1).path("text").asText(), "Text deltas joined");
        equal("end_turn", reply.stopReason, "Stop reason from message_delta");
        equal("claude-opus-5-5", reply.model, "Model from message_start");
        equal("msg_01", reply.id, "Response id");
        equal(2679L, reply.usage.path("input_tokens").asLong(), "Input tokens kept from message_start");
        equal(100L, reply.usage.path("cache_read_input_tokens").asLong(), "Cache read tokens kept");
        equal(510L, reply.usage.path("output_tokens").asLong(), "Output tokens replaced by message_delta");
        equal(null, reply.error, "No error");
    }

    /** A tool call arrives as an empty input object and JSON fragments; the stopped form never carries the call. */
    private static void accumulatorToolUse() throws Exception {
        AnthropicAgent.Accumulator reply = new AnthropicAgent.Accumulator();
        feed(reply, "message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_02\",\"model\":\"claude-opus-5-5\",\"usage\":{\"input_tokens\":472,\"output_tokens\":2}}}");
        feed(reply, "content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}");
        feed(reply, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Reading the file.\"}}");
        feed(reply, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
        feed(reply, "content_block_start", "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_01\",\"name\":\"read_file\",\"input\":{}}}");
        feed(reply, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"\"}}");
        feed(reply, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"path\\\": \\\"C:/wo\"}}");
        feed(reply, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"rk/a.txt\\\"}\"}}");
        feed(reply, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":1}");
        feed(reply, "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":89}}");
        ObjectNode complete = reply.message(true);
        equal(2, complete.path("content").size(), "Text and the call");
        JsonNode call = complete.path("content").get(1);
        equal("tool_use", call.path("type").asText(), "Tool use block");
        equal("toolu_01", call.path("id").asText(), "Call id");
        equal("C:/work/a.txt", call.path("input").path("path").asText(), "Input parsed from the JSON fragments");
        equal(1, AnthropicAgent.toolUses(complete).size(), "One call found");
        equal("tool_use", reply.stopReason, "Stopped for tool use");
        ObjectNode partial = reply.message(false);
        equal(1, partial.path("content").size(), "A stopped reply drops the call");
        equal("Reading the file.", partial.path("content").get(0).path("text").asText(), "The text stays");

        AnthropicAgent.Accumulator noInput = new AnthropicAgent.Accumulator();
        feed(noInput, "content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_02\",\"name\":\"list_dir\",\"input\":{}}}");
        feed(noInput, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
        equal(true, noInput.message(true).path("content").get(0).path("input").isObject(), "A call without fragments keeps an empty object");

        AnthropicAgent.Accumulator broken = new AnthropicAgent.Accumulator();
        feed(broken, "content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_03\",\"name\":\"x\",\"input\":{}}}");
        feed(broken, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"a\\\": \"}}");
        checks++;
        try { broken.message(true); throw new AssertionError("Truncated tool input must be rejected"); }
        catch (IllegalStateException expected) { /* rejected as required */ }

        AnthropicAgent.Accumulator failed = new AnthropicAgent.Accumulator();
        feed(failed, "error", "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}");
        equal(true, failed.error != null && failed.error.contains("overloaded_error"), "Stream error captured");
    }

    /** What goes back to the API from a stopped reply: finished text, signed thinking, never a call. */
    private static void stoppedReply() throws Exception {
        JsonNode message = JSON.readTree("{\"role\":\"assistant\",\"content\":["
                + "{\"type\":\"thinking\",\"thinking\":\"half\",\"signature\":\"\"},"
                + "{\"type\":\"thinking\",\"thinking\":\"done\",\"signature\":\"sig\"},"
                + "{\"type\":\"redacted_thinking\",\"data\":\"xyz\"},"
                + "{\"type\":\"text\",\"text\":\"\"},"
                + "{\"type\":\"text\",\"text\":\"Partial answer\"},"
                + "{\"type\":\"tool_use\",\"id\":\"toolu_09\",\"name\":\"read_file\",\"input\":{}}]}");
        ObjectNode visible = AnthropicAgent.modelVisible(message, true);
        equal(3, visible.path("content").size(), "Signed thinking, redacted thinking and the text");
        equal("done", visible.path("content").get(0).path("thinking").asText(), "Unsigned thinking dropped");
        equal("redacted_thinking", visible.path("content").get(1).path("type").asText(), "Redacted thinking kept");
        equal("Partial answer", visible.path("content").get(2).path("text").asText(), "Empty text dropped, partial text kept");
        equal(message, AnthropicAgent.modelVisible(message, false), "A completed reply goes back whole");
        equal(null, AnthropicAgent.modelVisible(JSON.readTree("{\"role\":\"assistant\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"x\",\"signature\":\"\"}]}"), true),
                "Nothing acceptable means no message");

        ObjectNode result = AnthropicAgent.toolResultBlock("toolu_09", "", false);
        equal(false, result.has("content"), "Empty result sends no content field");
        equal(false, result.has("is_error"), "Success sends no is_error");
        result = AnthropicAgent.toolResultBlock("toolu_09", "boom", true);
        equal("boom", result.path("content").asText(), "Error text");
        equal(true, result.path("is_error").asBoolean(), "Error flag");
        equal("toolu_09", result.path("tool_use_id").asText(), "Result names its call");
    }

    /** Saved events become alternating messages, with one user message carrying all of a reply's tool results in call order. */
    private static void rebuild() throws Exception {
        List<JsonNode> payloads = new ArrayList<>();
        payloads.add(JSON.readTree("{\"method\":\"ucai/submission\",\"params\":{\"id\":\"t1\",\"message\":{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"Read both files\"}]}}}"));
        payloads.add(JSON.readTree("{\"method\":\"anthropic/message\",\"params\":{\"turn\":\"t1\",\"round\":1,\"interrupted\":false,\"message\":{\"role\":\"assistant\",\"content\":["
                + "{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"s1\"},"
                + "{\"type\":\"tool_use\",\"id\":\"c1\",\"name\":\"read_file\",\"input\":{\"path\":\"a\"}},"
                + "{\"type\":\"tool_use\",\"id\":\"c2\",\"name\":\"read_file\",\"input\":{\"path\":\"b\"}}]}}}"));
        // Results saved out of call order, and the second one never saved: a crash while it ran.
        payloads.add(JSON.readTree("{\"method\":\"anthropic/toolResult\",\"params\":{\"turn\":\"t1\",\"callId\":\"c1\",\"name\":\"read_file\",\"success\":true,\"block\":{\"type\":\"tool_result\",\"tool_use_id\":\"c1\",\"content\":\"A\"}}}"));
        payloads.add(JSON.readTree("{\"method\":\"anthropic/message\",\"params\":{\"turn\":\"t1\",\"round\":2,\"interrupted\":true,\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"\"}]}}}"));
        payloads.add(JSON.readTree("{\"method\":\"ucai/submission\",\"params\":{\"id\":\"t2\",\"message\":{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"Again\"}]}}}"));
        final List<String> missing = new ArrayList<>();
        List<ObjectNode> messages = AnthropicAgent.rebuild(payloads, (turn, call) -> {
            missing.add(turn + ":" + call.path("id").asText());
            return AnthropicAgent.toolResultBlock(call.path("id").asText(), "unknown", true);
        });
        equal(List.of("t1:c2"), missing, "The unsaved result is asked for once");
        equal(4, messages.size(), "user, assistant, results, user; the empty stopped reply is left out");
        equal("user", messages.get(0).path("role").asText(), "Submission first");
        equal("assistant", messages.get(1).path("role").asText(), "Reply second");
        equal("s1", messages.get(1).path("content").get(0).path("signature").asText(), "Thinking goes back signed");
        JsonNode results = messages.get(2);
        equal("user", results.path("role").asText(), "Results are a user message");
        equal(2, results.path("content").size(), "Both results in one message");
        equal("c1", results.path("content").get(0).path("tool_use_id").asText(), "First call's result first");
        equal("A", results.path("content").get(0).path("content").asText(), "Saved result used");
        equal("c2", results.path("content").get(1).path("tool_use_id").asText(), "Second call's result second");
        equal(true, results.path("content").get(1).path("is_error").asBoolean(), "Unknown outcome reported as an error");
        equal("Again", messages.get(3).path("content").get(0).path("text").asText(), "Next submission last");
    }

    private static void config() {
        AnthropicConfig config = new AnthropicConfig();
        config.validate();
        equal(0, config.maxTokens, "New sessions send the model maximum");
        ObjectNode body = config.requestOptions(128000);
        equal(AnthropicConfig.DEFAULT_MODEL, body.path("model").asText(), "Default model");
        equal(128000, body.path("max_tokens").asInt(), "max_tokens always sent, as the agent resolved it");
        equal(true, body.path("stream").asBoolean(), "Streaming on");
        equal("adaptive", body.path("thinking").path("type").asText(), "A display choice alone sends adaptive thinking");
        equal("summarized", body.path("thinking").path("display").asText(), "Summarized display by default");
        equal(false, body.has("output_config"), "No effort by default");
        equal(false, body.has("temperature"), "No temperature by default");

        config.thinkingDisplay = "default";
        equal(null, config.thinkingOptions(), "Defaults send no thinking object");
        config.thinkingMode = "disabled";
        equal("disabled", config.thinkingOptions().path("type").asText(), "Disabled thinking");
        config.validate();
        config.thinkingDisplay = "summarized";
        rejected(config, "Display with disabled thinking");
        config.thinkingDisplay = "default";
        config.thinkingMode = "enabled";
        config.thinkingBudget = 500;
        rejected(config, "Budget below the API minimum");
        config.thinkingBudget = 40000;
        config.validate(); // With the model maximum the limit is unknown until sending; the API checks it.
        config.maxTokens = 32000;
        rejected(config, "Budget not below max_tokens");
        config.thinkingBudget = 10000;
        config.validate();
        equal(10000, config.thinkingOptions().path("budget_tokens").asInt(), "Budget sent in enabled mode");
        config.effort = "high";
        equal("high", config.requestOptions(config.maxTokens).path("output_config").path("effort").asText(), "Effort under output_config");
        config.temperature = 0.3;
        equal(0.3, config.requestOptions(config.maxTokens).path("temperature").asDouble(), "Temperature sent");
        config.temperature = 1.5;
        rejected(config, "Temperature above 1");
        config.temperature = null;
        config.maxTokens = -1;
        rejected(config, "max_tokens negative");
        config.maxTokens = 32000;
        config.mcpPort = 5;
        rejected(config, "MCP port on an API agent");
        config.mcpPort = 0;
        config.agentHome = "C:/x";
        rejected(config, "Agent home on an API agent");
        config.agentHome = null;
        config.betaHeaders = List.of("bad value");
        rejected(config, "Beta header with a space");
        config.betaHeaders = List.of("context-1m-2025-08-07");
        config.validate();
        config.baseUrl = "http://proxy";
        rejected(config, "Plain http base URL");
        config.baseUrl = null;

        ObjectNode withTools = config.requestOptions(config.maxTokens);
        config.parallelToolCalls = false;
        config.addTools(withTools, JSON.createArrayNode().add(JSON.createObjectNode().put("name", "read_file")));
        equal("auto", withTools.path("tool_choice").path("type").asText(), "Tool choice auto");
        equal(true, withTools.path("tool_choice").path("disable_parallel_tool_use").asBoolean(), "Parallel calls off maps to the API flag");
        config.mcpEnabled = true;
        config.instructions = "Be brief.";
        equal("Be brief.", config.systemMessage(), "System prompt is the instructions alone; nothing is generated");
        config.systemPrompt = "You are terse.";
        equal("You are terse.\n\nBe brief.", config.systemMessage(), "System prompt is the selected prompt then instructions");
        config.systemPromptMode = "none";
        equal("Be brief.", config.systemMessage(), "Mode none drops the selected prompt");
        config.instructions = "";
        equal("", config.systemMessage(), "Nothing configured sends no system prompt");
    }

    private static void catalogue() throws Exception {
        JsonNode response = JSON.readTree("{\"data\":["
                + "{\"type\":\"model\",\"id\":\"claude-opus-5-5\",\"display_name\":\"Claude Opus 5.5\",\"lifecycle\":\"active\",\"max_input_tokens\":1000000,"
                + "\"capabilities\":{\"effort\":{\"supported\":true,\"low\":{\"supported\":true},\"medium\":{\"supported\":true},\"high\":{\"supported\":true},\"xhigh\":{\"supported\":false},\"max\":{\"supported\":true}}}},"
                + "{\"type\":\"model\",\"id\":\"claude-haiku-4-5\",\"display_name\":\"Claude Haiku 4.5\",\"lifecycle\":\"deprecated\",\"capabilities\":{\"effort\":{\"supported\":false}}},"
                + "{\"type\":\"model\",\"id\":\"claude-2\",\"display_name\":\"Claude 2\",\"lifecycle\":\"retired\"}"
                + "],\"has_more\":false}");
        List<AgentModels.Choice> choices = AgentModels.parse(AgentType.ANTHROPIC, response);
        equal(3, choices.size(), "Default entry plus the two live models; the retired one is left out");
        AgentModels.Choice opus = choices.get(1);
        equal("claude-opus-5-5", opus.id(), "Model id");
        equal("Claude Opus 5.5 (claude-opus-5-5)", opus.label(), "Display name with the id");
        equal(List.of("", "low", "medium", "high", "max"), opus.efforts(), "Only supported efforts offered, in order");
        equal("context 1.0M tokens", opus.description(), "Context window described");
        equal(List.of(), choices.get(2).efforts(), "No advertised efforts falls back to the full list");
        equal("deprecated", choices.get(2).description(), "Deprecation noted");
        equal(List.of("", "low", "medium", "high", "xhigh", "max"), AgentModels.efforts(AgentType.ANTHROPIC, choices, "claude-haiku-4-5"), "Fallback effort list");
        equal(false, AgentModels.supports(choices, "claude-opus-5-5", "xhigh"), "An advertised list rules out an effort");
        equal(true, AgentModels.fallback(AgentType.ANTHROPIC).size() > 1, "Built-in seed before any read");
        equal(AgentModels.fallback(AgentType.ANTHROPIC).size(), AgentModels.parse(AgentType.ANTHROPIC, JSON.readTree("{\"data\":[]}")).size(), "Empty listing keeps the seed");
    }

    private static void feed(AnthropicAgent.Accumulator reply, String name, String json) throws Exception {
        reply.add(name, JSON.readTree(json));
    }

    private static void rejected(AnthropicConfig config, String message) {
        checks++;
        try {
            config.validate();
            throw new AssertionError(message + ": expected rejection");
        } catch (IllegalArgumentException expected) { /* rejected as required */ }
    }

    private static void equal(Object expected, Object actual, String message) {
        checks++;
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + ": expected " + expected + ", got " + actual);
        }
    }
}
