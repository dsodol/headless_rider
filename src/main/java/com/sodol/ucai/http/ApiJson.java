package com.sodol.ucai.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Strict JSON at the HTTP boundary; domain stores remain the source of validation. */
final class ApiJson {
    static final JsonMapper JSON = JsonMapper.builder().addModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    static {
        for (com.fasterxml.jackson.databind.cfg.CoercionInputShape shape : java.util.List.of(
                com.fasterxml.jackson.databind.cfg.CoercionInputShape.Integer,
                com.fasterxml.jackson.databind.cfg.CoercionInputShape.Float,
                com.fasterxml.jackson.databind.cfg.CoercionInputShape.Boolean)) {
            JSON.coercionConfigFor(com.fasterxml.jackson.databind.type.LogicalType.Textual)
                    .setCoercion(shape, com.fasterxml.jackson.databind.cfg.CoercionAction.Fail);
        }
    }
    static ObjectNode object() { return JSON.createObjectNode(); }
    static void fields(JsonNode node, String... allowed) {
        if (!node.isObject()) throw new IllegalArgumentException("Expected a JSON object.");
        Set<String> names = Set.of(allowed);
        Iterator<String> fields = node.fieldNames();
        while (fields.hasNext()) {
            String name = fields.next();
            if (!names.contains(name)) throw new IllegalArgumentException("Unknown field: " + name);
        }
    }
    static String text(JsonNode node, String key) {
        if (!node.path(key).isTextual()) throw new IllegalArgumentException(key + " must be a string.");
        return node.path(key).textValue();
    }
    static long revision(JsonNode node) {
        JsonNode value = node.path("revision");
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1)
            throw new IllegalArgumentException("A positive revision is required.");
        return value.longValue();
    }
    static UUID uuid(String value) {
        UUID id = UUID.fromString(value);
        if (!id.toString().equalsIgnoreCase(value)) throw new IllegalArgumentException("Expected a UUID.");
        return id;
    }
    static boolean bool(JsonNode node, String key) {
        if (!node.path(key).isBoolean()) throw new IllegalArgumentException(key + " must be a boolean.");
        return node.path(key).booleanValue();
    }
    static Map<String, String> strings(JsonNode node) {
        if (!node.isObject()) throw new IllegalArgumentException("Expected an object of strings.");
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            if (!field.getValue().isTextual()) throw new IllegalArgumentException("Expected string values.");
            result.put(field.getKey(), field.getValue().textValue());
        }
        return result;
    }
    static ObjectNode overlay(Object value, JsonNode changes) {
        if (!changes.isObject()) throw new IllegalArgumentException("Expected a JSON object.");
        ObjectNode result = JSON.valueToTree(value);
        for (Map.Entry<String, JsonNode> field : changes.properties()) result.set(field.getKey(), field.getValue());
        return result;
    }
    static String message(Throwable error) {
        while (error.getCause() != null && error != error.getCause()) error = error.getCause();
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
}
