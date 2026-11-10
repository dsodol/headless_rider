package com.sodol.japp.cli_util_apps.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.ucai.session.AgentModels;
import com.sodol.ucai.session.AgentType;

import java.util.List;
import java.util.Objects;

/**
 * Non-UI, non-network checks for the Claude Code model catalogue parser, fed entries copied from a
 * real list_models response. The parser once read only model/id/name, which this listing never
 * uses, so every entry was dropped and the pickers silently showed the built-in seed.
 */
public class ClaudeModelCatalogueChecks {
    private static int checks;
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        listing();
        textualListing();
        seed();
        System.out.println("ClaudeModelCatalogueChecks: " + checks + " checks passed");
    }

    private static void listing() throws Exception {
        JsonNode response = JSON.readTree("{\"models\":["
                + "{\"value\":\"default\",\"resolvedModel\":\"claude-opus-5-5\",\"displayName\":\"Default (recommended)\",\"description\":\"Opus 5.5 · Best for everyday, complex tasks\","
                + "\"supportsEffort\":true,\"supportedEffortLevels\":[\"low\",\"medium\",\"high\",\"xhigh\",\"max\"]},"
                + "{\"value\":\"fable\",\"resolvedModel\":\"claude-fable-5-1\",\"displayName\":\"Fable 5.1\",\"description\":\"For your toughest challenges\","
                + "\"supportsEffort\":true,\"supportedEffortLevels\":[\"low\",\"medium\",\"high\",\"xhigh\",\"max\"]},"
                + "{\"value\":\"claude-haiku-4-5-20251001\",\"resolvedModel\":\"claude-haiku-4-5-20251001\",\"displayName\":\"Haiku 4.5\",\"description\":\"Fastest for quick answers\"},"
                + "{\"value\":\"claude-opus-4-6\",\"resolvedModel\":\"claude-opus-4-6\",\"displayName\":\"Opus 4.6\",\"description\":\"Best for everyday, complex tasks\","
                + "\"supportsEffort\":true,\"supportedEffortLevels\":[\"low\",\"medium\",\"high\",\"max\"]},"
                + "{\"value\":\"claude-future\",\"displayName\":\"Future\",\"supportsEffort\":true}"
                + "]}");
        List<AgentModels.Choice> choices = AgentModels.parse(AgentType.CLAUDE, response);
        equal(List.of("", "fable", "claude-haiku-4-5-20251001", "claude-opus-4-6", "claude-future"),
                choices.stream().map(AgentModels.Choice::id).toList(), "Entries read from value; the CLI default is UCAI's empty entry");

        AgentModels.Choice standard = choices.get(0);
        equal(AgentModels.defaultLabel(AgentType.CLAUDE), standard.label(), "Default entry keeps UCAI's label");
        equal("claude-opus-5-5 · Opus 5.5 · Best for everyday, complex tasks", standard.description(), "Default names the model it runs");
        equal(List.of("", "low", "medium", "high", "xhigh", "max"), AgentModels.efforts(AgentType.CLAUDE, choices, ""), "Default offers its model's efforts");

        AgentModels.Choice fable = choices.get(1);
        equal("Fable 5.1 (fable)", fable.label(), "Display name with the alias");
        equal("claude-fable-5-1 · For your toughest challenges", fable.description(), "Alias names the model it resolves to");
        equal(List.of("", "low", "medium", "high", "xhigh", "max"), fable.efforts(), "Advertised efforts in order");
        equal("Fable 5.1 (fable)", AgentModels.display(AgentType.CLAUDE, fable), "Picker shows the version an alias runs");
        equal("Claude Code default", AgentModels.display(AgentType.CLAUDE, standard), "Picker shows the default entry by the agent's name");
        equal("Haiku 4.5 (claude-haiku-4-5-20251001)", AgentModels.display(AgentType.CLAUDE, choices.get(2)), "Picker shows a full id with its name");

        AgentModels.Choice haiku = choices.get(2);
        equal("Fastest for quick answers", haiku.description(), "A full id is not repeated in its description");
        equal(List.of(""), AgentModels.efforts(AgentType.CLAUDE, choices, haiku.id()), "No effort support offers only the default");
        equal(false, AgentModels.supports(choices, haiku.id(), "high"), "An effort is ruled out for a model without effort support");
        equal(true, AgentModels.supports(choices, haiku.id(), ""), "The default effort always fits");

        equal(false, AgentModels.supports(choices, "claude-opus-4-6", "xhigh"), "A level the model does not name is ruled out");
        equal(true, AgentModels.supports(choices, "claude-opus-4-6", "max"), "A named level is allowed");

        equal(List.of(), choices.get(4).efforts(), "Effort support without named levels falls back to the full list");
        equal(true, AgentModels.supports(choices, "claude-unlisted", "max"), "A model the list does not know is not ruled out");
    }

    private static void textualListing() throws Exception {
        List<AgentModels.Choice> choices = AgentModels.parse(AgentType.CLAUDE, JSON.readTree("{\"models\":[\"opus\",\"sonnet\"]}"));
        equal(List.of("", "opus", "sonnet"), choices.stream().map(AgentModels.Choice::id).toList(), "Plain names accepted");
        equal(List.of(), choices.get(1).efforts(), "A plain name advertises nothing");
        equal("opus", AgentModels.display(AgentType.CLAUDE, choices.get(1)), "A plain name shows as itself");
    }

    private static void seed() throws Exception {
        int seed = AgentModels.fallback(AgentType.CLAUDE).size();
        equal(seed, AgentModels.parse(AgentType.CLAUDE, JSON.readTree("{\"models\":[]}")).size(), "Empty listing keeps the seed");
        equal(seed, AgentModels.parse(AgentType.CLAUDE, JSON.readTree(
                "{\"models\":[{\"value\":\"default\",\"resolvedModel\":\"claude-opus-5-5\"}]}")).size(), "Only the CLI default keeps the seed");
        equal(true, AgentModels.fallback(AgentType.CLAUDE).stream().anyMatch(choice -> choice.id().equals("fable")),
                "Seed carries the fable alias, which follows new Fable releases");
    }

    private static void equal(Object expected, Object actual, String message) {
        checks++;
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + ": expected " + expected + ", got " + actual);
        }
    }
}
