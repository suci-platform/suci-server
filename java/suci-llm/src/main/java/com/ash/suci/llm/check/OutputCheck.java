// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.check;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The checks on what a model answered, in order:
 * <ol>
 * <li>it is one JSON document (nothing before or after it) and it meets the JSON Schema of the request; otherwise the call is
 * {@code INVALID_OUTPUT} and nothing of it is used;</li>
 * <li>span grounding: each item of {@code items} must quote, in {@code span}, text found verbatim in the passage, and its {@code value}
 * (and {@code valueHi}, if any) must appear in that span. An item that fails is dropped, not repaired. A grounded item gains
 * {@code start} and {@code end}, the span's character offsets in the passage (the first occurrence).</li>
 * </ol>
 * Placeholders are put back ({@link Redaction#restore}) before grounding, so the check is always against the passage as the Edition has it.
 */
public final class OutputCheck {

    /** What the checks kept. {@code invalid}: the answer failed the schema (then {@code items} is empty). */
    public record Checked(boolean invalid, String reason, ArrayNode items, int dropped) {
    }

    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64).maxStringLength(1_000_000).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final SchemaRegistry REGISTRY = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
    private static final Map<String, Schema> SCHEMAS = new ConcurrentHashMap<>();

    private OutputCheck() {
    }

    /** The schema, compiled once per text; refuses one that is not a JSON Schema object or that refers outside itself. */
    public static Schema schema(String schemaJson) {
        return SCHEMAS.computeIfAbsent(schemaJson, s -> {
            JsonNode node;
            try {
                node = JSON.readTree(s);
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("The output schema is not JSON.");
            }
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("The output schema is a JSON object.");
            }
            if (refersOutside(node)) {
                // a remote $ref would make the validator fetch it: a schema is checked with no network at all
                throw new IllegalArgumentException("The output schema may only refer to itself.");
            }
            return REGISTRY.getSchema(node);
        });
    }

    private static boolean refersOutside(JsonNode n) {
        if (n.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = n.properties().iterator(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                if ((e.getKey().equals("$ref") || e.getKey().equals("$dynamicRef")) && e.getValue().isTextual() && !e.getValue().asText().startsWith("#")) {
                    return true;
                }
                if (e.getKey().equals("$id") || e.getKey().equals("$schema") && e.getValue().isTextual()
                        && !e.getValue().asText().equals("https://json-schema.org/draft/2020-12/schema")) {
                    return true;
                }
                if (refersOutside(e.getValue())) {
                    return true;
                }
            }
        } else if (n.isArray()) {
            for (JsonNode c : n) {
                if (refersOutside(c)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Checks {@code answer} (the model's raw text) against the schema and grounds its items in {@code passage}. */
    public static Checked check(String answer, String schemaJson, String passage, Redaction redaction) {
        Schema schema = schema(schemaJson);
        JsonNode root;
        try {
            root = JSON.readTree(answer == null ? "" : answer.strip());
        } catch (JsonProcessingException e) {
            return new Checked(true, "The answer is not one JSON document.", JSON.createArrayNode(), 0);
        }
        if (root == null || root.isMissingNode()) {
            return new Checked(true, "The answer is empty.", JSON.createArrayNode(), 0);
        }
        List<com.networknt.schema.Error> errors = schema.validate(root);
        if (!errors.isEmpty()) {
            return new Checked(true, "The answer does not meet its schema (" + errors.size() + " errors).", JSON.createArrayNode(), 0);
        }
        ArrayNode kept = JSON.createArrayNode();
        int dropped = 0;
        JsonNode items = root.path("items");
        if (!items.isArray()) {
            return new Checked(true, "The answer has no items array.", kept, 0);
        }
        for (JsonNode item : items) {
            ObjectNode restored = restore(item, redaction);
            if (restored == null) {
                dropped++;
                continue;
            }
            String span = restored.path("span").asText();
            int at = span.isEmpty() ? -1 : passage.indexOf(span);
            if (at < 0 || !inSpan(restored.path("value"), span) || restored.has("valueHi") && !inSpan(restored.get("valueHi"), span)) {
                dropped++;
                continue;
            }
            restored.put("start", at);
            restored.put("end", at + span.length());
            kept.add(restored);
        }
        return new Checked(false, null, kept, dropped);
    }

    /** The item with placeholders put back in its texts; null when it is not an object with a text span. */
    private static ObjectNode restore(JsonNode item, Redaction redaction) {
        if (!item.isObject() || !item.path("span").isTextual()) {
            return null;
        }
        ObjectNode out = JSON.createObjectNode();
        for (Iterator<Map.Entry<String, JsonNode>> it = item.properties().iterator(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode v = e.getValue();
            out.set(e.getKey(), v.isTextual() ? JSON.getNodeFactory().textNode(redaction.restore(v.asText())) : v.deepCopy());
        }
        return out;
    }

    /** A value appears in its span: as written, or (a number) as its digits with the span's thousands separators removed. */
    static boolean inSpan(JsonNode value, String span) {
        if (value == null || value.isMissingNode() || value.isNull()) {
            return false;
        }
        String v = value.isTextual() ? value.asText().strip() : value.isNumber() ? value.decimalValue().stripTrailingZeros().toPlainString() : null;
        if (v == null || v.isEmpty()) {
            return false;
        }
        if (span.contains(v)) {
            return true;
        }
        String bare = span.replaceAll("(?<=\\d)[,\u00a0\u202f ](?=\\d{3})", "");
        return v.matches("-?[0-9]+(\\.[0-9]+)?") && bare.contains(v);
    }

    /** The JSON text of the kept items, as the gateway hands them on. */
    public static String json(Checked c) {
        ObjectNode o = JSON.createObjectNode();
        o.set("items", c.items());
        o.put("dropped", c.dropped());
        return o.toString();
    }
}
