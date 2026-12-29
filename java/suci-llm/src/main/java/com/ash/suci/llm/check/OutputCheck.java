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

    /** Checks {@code answer} (the model's raw text) against the schema and grounds its items in {@code passage}, of unknown language. */
    public static Checked check(String answer, String schemaJson, String passage, Redaction redaction) {
        return check(answer, schemaJson, passage, redaction, null);
    }

    /**
     * As above, for a passage in {@code lang} (ISO 639-1, as the front matter gives it; null or {@code und}: unknown), which decides how a
     * number in a span is read ({@link NumberStyle}).
     */
    public static Checked check(String answer, String schemaJson, String passage, Redaction redaction, String lang) {
        NumberStyle style = NumberStyle.of(lang);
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
            if (at < 0 || !inSpan(restored.path("value"), span, style) || restored.has("valueHi") && !inSpan(restored.get("valueHi"), span, style)) {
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

    /**
     * How a passage writes numbers. ENGLISH: ',' groups thousands and '.' is the decimal mark. CONTINENTAL (French, German and the other
     * languages that write a decimal comma): ',' is the decimal mark and '.' groups thousands. In both, a space, a no-break space, a thin space
     * or a narrow no-break space groups thousands. UNKNOWN (no language given): a number counts only where it has one reading in all styles.
     */
    public enum NumberStyle {
        ENGLISH, CONTINENTAL, UNKNOWN;

        private static final java.util.Set<String> DECIMAL_COMMA = java.util.Set.of("fr", "de", "es", "it", "pt", "nl", "da", "sv", "nb", "nn", "no", "fi",
                "pl", "cs", "sk", "sl", "hr", "ro", "hu", "el", "tr", "ru", "uk", "bg", "lt", "lv", "et", "ca", "eu", "gl", "lb");

        public static NumberStyle of(String lang) {
            if (lang == null || lang.isBlank() || lang.equalsIgnoreCase("und")) {
                return UNKNOWN;
            }
            String l = lang.strip().toLowerCase(java.util.Locale.ROOT);
            int cut = l.indexOf('-') >= 0 ? l.indexOf('-') : l.indexOf('_');
            l = cut > 0 ? l.substring(0, cut) : l;
            return DECIMAL_COMMA.contains(l) ? CONTINENTAL : l.equals("en") || l.equals("ja") || l.equals("zh") || l.equals("ko") ? ENGLISH : UNKNOWN;
        }
    }

    /** A number as written: digits, with group separators or a decimal mark between digits, and a sign. */
    private static final java.util.regex.Pattern NUMBER = java.util.regex.Pattern.compile("[-+]?\\d(?:[\\d.,\u00a0\u202f\u2009 ]*\\d)?");

    /**
     * A value appears in its span: as written, or (a number) as the same number written in the span, each read in the passage's style. So
     * {@code 7.25} is in {@code 7,25 %} of a French passage, and {@code 50000000} in {@code 50 000 000 EUR}.
     */
    static boolean inSpan(JsonNode value, String span) {
        return inSpan(value, span, NumberStyle.UNKNOWN);
    }

    static boolean inSpan(JsonNode value, String span, NumberStyle style) {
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
        if (!NUMBER.matcher(v).matches()) {
            return false;
        }
        // a JSON number is always written with a '.' decimal mark, whatever the passage's language
        java.util.Set<java.math.BigDecimal> want = value.isNumber() ? java.util.Set.of(value.decimalValue().stripTrailingZeros()) : readings(v, style);
        if (want.size() != 1) {
            return false;
        }
        java.util.regex.Matcher m = NUMBER.matcher(span);
        while (m.find()) {
            if (want.equals(readings(m.group(), style))) {
                return true;
            }
            // a run that is not one number may be several, as in "1,500, 20 and 3" or "7,25 8": each piece, split first where a mark is
            // followed by a space, then at any space
            for (String cut : new String[] {"[.,][ \u00a0\u202f\u2009]+(?=[-+]?\\d)", "[.,]?[ \u00a0\u202f\u2009]+(?=[-+]?\\d)"}) {
                for (String piece : m.group().split(cut)) {
                    if (!piece.equals(m.group()) && want.equals(readings(piece, style))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * The numbers {@code text} can be in {@code style}: none or one; for UNKNOWN, what either style reads, so two when they disagree
     * ({@code 1,500}), which then grounds nothing.
     */
    static java.util.Set<java.math.BigDecimal> readings(String text, NumberStyle style) {
        if (style == NumberStyle.UNKNOWN) {
            java.util.Set<java.math.BigDecimal> both = new java.util.HashSet<>();
            for (NumberStyle st : new NumberStyle[] {NumberStyle.ENGLISH, NumberStyle.CONTINENTAL}) {
                java.math.BigDecimal n = read(text, st);
                if (n != null) {
                    both.add(n);
                }
            }
            return both;
        }
        java.math.BigDecimal n = read(text, style);
        return n == null ? java.util.Set.of() : java.util.Set.of(n);
    }

    /**
     * One number in one style, or null when it is not well formed there. A group separator must be followed by exactly three digits, and the
     * groups by the decimal mark or the end. A '.' in a continental number that is not followed by three digits is read as a decimal mark,
     * since a model often writes English numbers whatever the passage's language ({@code 7.25} for {@code 7,25}); English reads a ','
     * that way only where it cannot group thousands ({@code 7,25}).
     */
    static java.math.BigDecimal read(String text, NumberStyle style) {
        String t = text.strip();
        String sign = "";
        if (t.startsWith("-") || t.startsWith("+")) {
            sign = t.startsWith("-") ? "-" : "";
            t = t.substring(1);
        }
        char decimal = style == NumberStyle.CONTINENTAL ? ',' : '.', other = style == NumberStyle.CONTINENTAL ? '.' : ',';
        String spaces = " \u00a0\u202f\u2009";
        int mark = t.indexOf(decimal);
        if (mark < 0) {
            // no decimal mark of this style: the other mark is a group separator if it groups threes, else (once) a decimal mark
            int o = t.indexOf(other);
            if (o >= 0 && t.indexOf(other, o + 1) < 0 && !groups(t.substring(o), String.valueOf(other))) {
                mark = o;
            }
        } else if (t.indexOf(decimal, mark + 1) >= 0) {
            return null;                                       // two decimal marks
        }
        String whole = mark < 0 ? t : t.substring(0, mark), frac = mark < 0 ? "" : t.substring(mark + 1);
        if (!frac.matches("\\d+") && mark >= 0) {
            return null;
        }
        String seps = spaces + (mark >= 0 && t.charAt(mark) == other ? "" : String.valueOf(other));
        String digits = whole;
        int first = firstSeparator(whole, seps);
        if (first >= 0) {
            if (first == 0 || first > 3 || !whole.substring(0, first).matches("\\d+") || !groups(whole.substring(first), seps)) {
                return null;
            }
            digits = whole.replaceAll("[" + java.util.regex.Pattern.quote(seps) + "]", "");
        }
        if (!digits.matches("\\d+")) {
            return null;
        }
        return new java.math.BigDecimal(sign + digits + (frac.isEmpty() ? "" : "." + frac)).stripTrailingZeros();
    }

    private static int firstSeparator(String s, String seps) {
        for (int i = 0; i < s.length(); i++) {
            if (seps.indexOf(s.charAt(i)) >= 0) {
                return i;
            }
        }
        return -1;
    }

    /** {@code s} is one or more groups of a separator from {@code seps} (one kind throughout) and three digits. */
    private static boolean groups(String s, String seps) {
        if (s.isEmpty() || seps.indexOf(s.charAt(0)) < 0) {
            return false;
        }
        char sep = s.charAt(0);
        for (int i = 0; i < s.length(); i += 4) {
            if (i + 4 > s.length() || s.charAt(i) != sep || !s.substring(i + 1, i + 4).matches("\\d{3}")) {
                return false;
            }
        }
        return true;
    }

    /** The JSON text of the kept items, as the gateway hands them on. */
    public static String json(Checked c) {
        ObjectNode o = JSON.createObjectNode();
        o.set("items", c.items());
        o.put("dropped", c.dropped());
        return o.toString();
    }
}
