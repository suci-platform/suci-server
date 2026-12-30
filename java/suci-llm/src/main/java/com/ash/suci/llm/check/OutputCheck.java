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
 * (and {@code valueHi}, if any) must appear in that span: a number as the same number written there, read in the passage's language,
 * perhaps with a scale word after it. A span that differs from the passage only by an upper-case first letter is taken as the passage's
 * text. An item that fails is dropped, not repaired. A grounded item gains {@code start} and {@code end}, the span's character offsets in the passage (the first occurrence).</li>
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
        Document doc = document(answer, schemaJson);
        if (doc.root() == null) {
            return new Checked(true, doc.reason(), JSON.createArrayNode(), 0);
        }
        JsonNode root = doc.root();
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
            if (at < 0 && !span.isEmpty() && Character.isUpperCase(span.charAt(0))) {
                // a quote that starts a sentence the passage does not ("The leverage ratio ..." of "At X, the leverage ratio ..."): the same
                // text but for its first letter's case; the span kept is the passage's own text
                String lower = span.substring(0, 1).toLowerCase(java.util.Locale.ROOT) + span.substring(1);
                at = passage.indexOf(lower);
                if (at >= 0) {
                    span = lower;
                    restored.put("span", lower);
                }
            }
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

    /** A model's answer read as one JSON document that meets its schema ({@code root}), or why not ({@code reason}, one sentence). */
    public record Document(JsonNode root, String reason) {
    }

    /**
     * The first check, alone: {@code answer} is one JSON document (nothing before or after it, no duplicate keys) and meets the schema. Used by
     * Tier 3 before span grounding and by the Librarian's door before the quote check (S14).
     */
    public static Document document(String answer, String schemaJson) {
        Schema schema = schema(schemaJson);
        JsonNode root;
        try {
            root = JSON.readTree(answer == null ? "" : answer.strip());
        } catch (JsonProcessingException e) {
            return new Document(null, "The answer is not one JSON document.");
        }
        if (root == null || root.isMissingNode()) {
            return new Document(null, "The answer is empty.");
        }
        List<com.networknt.schema.Error> errors = schema.validate(root);
        if (!errors.isEmpty()) {
            return new Document(null, "The answer does not meet its schema (" + errors.size() + " errors).");
        }
        return new Document(root, null);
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
        java.math.BigDecimal want;
        boolean percent = false;
        if (value.isNumber()) {
            want = value.decimalValue();                       // a JSON number always has a '.' decimal mark, whatever the passage's language
        } else {
            // a number, perhaps with its currency (before or after) or a percent sign; what decorates it must be in the span too
            java.util.regex.Matcher d = DECORATED.matcher(v);
            if (!d.matches()) {
                return false;
            }
            String currency = d.group(1) != null ? d.group(1) : d.group(3) != null && !d.group(3).equals("%") ? d.group(3) : null;
            if (currency != null && !span.contains(currency)) {
                return false;
            }
            percent = "%".equals(d.group(3));
            java.util.Set<java.math.BigDecimal> r = readings(d.group(2), style);
            if (r.size() != 1) {
                return false;
            }
            want = r.iterator().next();
        }
        java.util.regex.Matcher m = NUMBER.matcher(span);
        while (m.find()) {
            if (same(m.group(), span.substring(m.end()), want, percent, style)) {
                return true;
            }
            // a run that is not one number may be several, as in "1,500, 20 and 3" or "7,25 8": each piece, split first where a mark is
            // followed by a space, then at any space
            for (String cut : new String[] {"[.,][ \u00a0\u202f\u2009]+(?=[-+]?\\d)", "[.,]?[ \u00a0\u202f\u2009]+(?=[-+]?\\d)"}) {
                java.util.regex.Matcher c = java.util.regex.Pattern.compile(cut).matcher(m.group());
                int from = 0;
                boolean split = false;
                while (c.find()) {
                    split = true;
                    if (same(m.group().substring(from, c.start()), m.group().substring(c.start()) + span.substring(m.end()), want, percent, style)) {
                        return true;
                    }
                    from = c.end();
                }
                if (split && same(m.group().substring(from), span.substring(m.end()), want, percent, style)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The amount {@code text} states, read in {@code lang}'s style: a number with any currency code or sign, percent sign and scale word
     * ({@code GBP 15 million}, {@code 83,25 %}, {@code 5 Mio. EUR}); null when it is not one amount.
     */
    public static java.math.BigDecimal amount(String text, String lang) {
        if (text == null) {
            return null;
        }
        NumberStyle style = NumberStyle.of(lang);
        String t = text.strip();
        java.math.BigDecimal scale = java.math.BigDecimal.ONE;
        java.util.regex.Matcher w = java.util.regex.Pattern.compile("^(.*\\d)" + SCALE_AFTER.pattern() + "\\s*([A-Z]{3}|[$€£¥])?$",
                java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE).matcher(t);
        if (w.matches()) {
            scale = scale(w.group(2), style);
            if (scale == null) {
                return null;
            }
            t = w.group(1) + (w.group(3) == null ? "" : " " + w.group(3));
        }
        java.util.regex.Matcher d = DECORATED.matcher(t);
        if (!d.matches()) {
            return null;
        }
        java.util.Set<java.math.BigDecimal> r = readings(d.group(2), style);
        return r.size() == 1 ? r.iterator().next().multiply(scale) : null;
    }

    /** A value: a number, with a currency code or sign before or after it, or a percent sign after it. */
    private static final java.util.regex.Pattern DECORATED = java.util.regex.Pattern.compile(
            "(?:([A-Z]{3}|[$€£¥])[ \u00a0\u202f]?)?([-+]?\\d(?:[\\d.,\u00a0\u202f\u2009 ]*\\d)?)(?:[ \u00a0\u202f]?(%|[A-Z]{3}|[$€£¥]))?");
    private static final java.util.regex.Pattern PERCENT_AFTER = java.util.regex.Pattern.compile("[ \u00a0\u202f\u2009]?%");
    private static final java.util.regex.Pattern SCALE_AFTER = java.util.regex.Pattern.compile(
            "[ \u00a0\u202f\u2009]?(thousand|millions?|millionen|mio\\.?|billions?|billionen|bn|trillions?|milliards?|milliarden?|mrd\\.?|md|tsd\\.?)(?![\\p{L}])",
            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE);

    /**
     * {@code number}, written in the span and followed there by {@code after}, is {@code want}: as written, or scaled by the word after it
     * ({@code 15 million}, {@code 5 Mio.}, {@code 2,5 milliards}). A value with a percent sign needs one after the number.
     */
    private static boolean same(String number, String after, java.math.BigDecimal want, boolean percent, NumberStyle style) {
        java.util.Set<java.math.BigDecimal> r = readings(number, style);
        if (r.size() != 1) {
            return false;
        }
        java.math.BigDecimal n = r.iterator().next();
        if (percent) {
            return PERCENT_AFTER.matcher(after).lookingAt() && n.compareTo(want) == 0;
        }
        if (n.compareTo(want) == 0) {
            return true;
        }
        java.util.regex.Matcher s = SCALE_AFTER.matcher(after);
        java.math.BigDecimal scale = s.lookingAt() ? scale(s.group(1), style) : null;
        return scale != null && n.multiply(scale).compareTo(want) == 0;
    }

    /**
     * What a scale word multiplies by, in the passage's style: "billion" is a thousand million in English and a million million in French
     * and German, so it counts for no language when the language is unknown.
     */
    static java.math.BigDecimal scale(String word, NumberStyle style) {
        String w = word.toLowerCase(java.util.Locale.ROOT).replace(".", "");
        int zeros = switch (w) {
            case "thousand", "tsd" -> 3;
            case "million", "millions", "millionen", "mio" -> 6;
            case "milliard", "milliards", "milliarde", "milliarden", "mrd", "md" -> 9;
            case "billion", "billions", "bn" -> style == NumberStyle.ENGLISH ? 9 : style == NumberStyle.CONTINENTAL && !w.equals("bn") ? 12 : -1;
            case "billionen" -> style == NumberStyle.CONTINENTAL ? 12 : -1;
            case "trillion", "trillions" -> style == NumberStyle.ENGLISH ? 12 : -1;
            default -> -1;
        };
        return zeros < 0 ? null : java.math.BigDecimal.TEN.pow(zeros);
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
