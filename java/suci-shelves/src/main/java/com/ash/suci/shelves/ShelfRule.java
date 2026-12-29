// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import com.ash.suci.core.CallNumber;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * A dynamic Shelf's rule: a closed JSON tree (owner decision 1), at most {@value #MAX_NODES} nodes and {@value #MAX_DEPTH} deep. Every node is
 * an object with exactly one key:
 * <ul>
 * <li>{@code {"and": [..]}}, {@code {"or": [..]}}, {@code {"not": {..}}};</li>
 * <li>{@code {"under": ["<call number>", ..]}}: the Volume lies under one of these nodes. The top level must have one (the rule itself, or a
 * child of a top-level {@code and}); the matcher routes by it. Stored by node id ({@code {"node": "<uuid>"}}), so a move needs no new rule;</li>
 * <li>{@code {"meta": {"source": "collected"|"extracted", "key": k, "op": "eq"|"in"|"exists"|"prefix"|"lt"|"gt", "value": v}}}: a plain
 * top-level key of the card's JSON. An ENVELOPE Edition's extracted keys come from its sealed text, so they never match;</li>
 * <li>{@code {"classification": [..]}};</li>
 * <li>{@code {"fact": {"concept"?, "kind"?, "currency"?, "op": "eq"|"in"|"exists"|"lt"|"gt", "value"}}}: a Tier 1 or Tier 2 fact;</li>
 * <li>{@code {"type": classIri}}: an {@code rdf:type} in the Edition's own graph, subclasses expanded when compiled;</li>
 * <li>{@code {"validatedAgainst": ontologyIri}}, {@code {"effectiveBetween": {"from"?, "to"?}}}.</li>
 * </ul>
 * Locality: every atom reads only the Edition's own immutable content (its card, its facts, its graph, its validation) and the pinned ontology;
 * none names another document, a Domain KG, a saved search or a search score. A new atom needs the locality sign-off before it is added here.
 */
public sealed interface ShelfRule {

    int MAX_NODES = 32, MAX_DEPTH = 6, MAX_LIST = 200, MAX_TEXT = 1000;

    record And(List<ShelfRule> all) implements ShelfRule {
        public And {
            all = List.copyOf(all);
        }
    }

    record Or(List<ShelfRule> any) implements ShelfRule {
        public Or {
            any = List.copyOf(any);
        }
    }

    record Not(ShelfRule rule) implements ShelfRule {
    }

    /** A node of an {@code under}: the Call Number the author wrote, or the node id it was resolved to (and is stored as). */
    record NodeRef(CallNumber callNumber, UUID id) {
    }

    record Under(List<NodeRef> nodes) implements ShelfRule {
        public Under {
            nodes = List.copyOf(nodes);
        }
    }

    /** {@code values}: Strings, BigDecimals or Booleans; none for {@code exists}, several for {@code in}, one otherwise. */
    record Meta(String source, String key, String op, List<Object> values) implements ShelfRule {
        public Meta {
            values = List.copyOf(values);
        }
    }

    record Classification(List<String> values) implements ShelfRule {
        public Classification {
            values = List.copyOf(values);
        }
    }

    record Fact(String concept, String kind, String currency, String op, List<BigDecimal> values) implements ShelfRule {
        public Fact {
            values = List.copyOf(values);
        }
    }

    record Type(String classIri) implements ShelfRule {
    }

    record ValidatedAgainst(String ontologyIri) implements ShelfRule {
    }

    record EffectiveBetween(Instant from, Instant to) implements ShelfRule {
    }

    ObjectMapper JSON = new ObjectMapper();
    Set<String> META_OPS = Set.of("eq", "in", "exists", "prefix", "lt", "gt");
    Set<String> FACT_OPS = Set.of("eq", "in", "exists", "lt", "gt");
    Set<String> FACT_KINDS = Set.of("AMOUNT", "RATIO", "PERCENT", "THRESHOLD", "LIMIT", "DATE", "DURATION", "COUNT", "QUANTITY");
    Pattern KEY = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.:\\-]{0,199}");
    Pattern IRI = Pattern.compile("[A-Za-z][A-Za-z0-9+.\\-]*:[^\\s<>\"{}|\\\\^`]{1,2000}");
    Pattern CURRENCY = Pattern.compile("[A-Z]{3}");
    Pattern CLASSIFICATION = Pattern.compile("[A-Za-z0-9_\\-]{1,64}");

    /** Parses a rule, in the form an author writes or the form it is stored in; refuses anything outside the closed tree in one sentence. */
    static ShelfRule parse(String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw ShelfException.invalid("The rule is not valid JSON.");
        }
        if (root == null || root.isMissingNode() || root.isNull()) {
            throw ShelfException.invalid("The rule is empty.");
        }
        int[] count = {0};
        ShelfRule r = node(root, 1, count);
        if (topUnder(r).isEmpty()) {
            throw ShelfException.invalid("A rule needs an under at its top level.");
        }
        return r;
    }

    /** The {@code under} atoms that must all hold for the rule to match: the rule itself, or the children of a top-level {@code and}. */
    static List<Under> topUnder(ShelfRule r) {
        if (r instanceof Under u) {
            return List.of(u);
        }
        if (r instanceof And a) {
            return a.all().stream().filter(Under.class::isInstance).map(Under.class::cast).toList();
        }
        return List.of();
    }

    private static ShelfRule node(JsonNode n, int depth, int[] count) {
        if (depth > MAX_DEPTH) {
            throw ShelfException.invalid("A rule is at most " + MAX_DEPTH + " levels deep.");
        }
        if (++count[0] > MAX_NODES) {
            throw ShelfException.invalid("A rule has at most " + MAX_NODES + " nodes.");
        }
        if (!n.isObject() || n.size() != 1) {
            throw ShelfException.invalid("Each node of a rule is an object with exactly one key.");
        }
        Map.Entry<String, JsonNode> e = n.properties().iterator().next();
        JsonNode v = e.getValue();
        return switch (e.getKey()) {
            case "and", "or" -> {
                if (!v.isArray() || v.isEmpty()) {
                    throw ShelfException.invalid("An " + e.getKey() + " takes a list of rules.");
                }
                List<ShelfRule> kids = new ArrayList<>();
                for (JsonNode k : v) {
                    kids.add(node(k, depth + 1, count));
                }
                yield e.getKey().equals("and") ? new And(kids) : new Or(kids);
            }
            case "not" -> new Not(node(v, depth + 1, count));
            case "under" -> new Under(list(v, "under").stream().map(ShelfRule::nodeRef).toList());
            case "meta" -> meta(v);
            case "classification" -> new Classification(list(v, "classification").stream().map(x -> text(x, CLASSIFICATION, "A classification")).toList());
            case "fact" -> fact(v);
            case "type" -> new Type(text(v, IRI, "A type"));
            case "validatedAgainst" -> new ValidatedAgainst(text(v, IRI, "An ontology"));
            case "effectiveBetween" -> {
                fields(v, "effectiveBetween", Set.of("from", "to"));
                Instant from = instant(v.get("from")), to = instant(v.get("to"));
                if (from == null && to == null) {
                    throw ShelfException.invalid("An effectiveBetween needs a from or a to.");
                }
                if (from != null && to != null && !to.isAfter(from)) {
                    throw ShelfException.invalid("An effectiveBetween ends after it starts.");
                }
                yield new EffectiveBetween(from, to);
            }
            default -> throw ShelfException.invalid("A rule has no atom named " + clip(e.getKey()) + ".");
        };
    }

    private static NodeRef nodeRef(JsonNode x) {
        if (x.isTextual()) {
            try {
                return new NodeRef(CallNumber.parse(x.asText()), null);
            } catch (RuntimeException bad) {
                throw ShelfException.invalid("An under names Call Numbers, and " + clip(x.asText()) + " is not one.");
            }
        }
        if (x.isObject() && x.size() == 1 && x.get("node") != null && x.get("node").isTextual()) {
            try {
                return new NodeRef(null, UUID.fromString(x.get("node").asText()));
            } catch (IllegalArgumentException bad) {
                throw ShelfException.invalid("An under node id is a UUID.");
            }
        }
        throw ShelfException.invalid("An under names Call Numbers.");
    }

    private static Meta meta(JsonNode v) {
        fields(v, "meta", Set.of("source", "key", "op", "value"));
        String source = v.path("source").asText("");
        if (!source.equals("collected") && !source.equals("extracted")) {
            throw ShelfException.invalid("A meta source is collected or extracted.");
        }
        String key = text(v.get("key"), KEY, "A meta key");
        String op = v.path("op").asText("");
        if (!META_OPS.contains(op)) {
            throw ShelfException.invalid("A meta op is one of eq, in, exists, prefix, lt or gt.");
        }
        List<Object> values = values(v.get("value"), op, "meta");
        if (op.equals("prefix") && !(values.getFirst() instanceof String)) {
            throw ShelfException.invalid("A meta prefix is a string.");
        }
        if ((op.equals("lt") || op.equals("gt")) && values.getFirst() instanceof Boolean) {
            throw ShelfException.invalid("A meta lt or gt compares a number or a string.");
        }
        return new Meta(source, key, op, values);
    }

    private static Fact fact(JsonNode v) {
        fields(v, "fact", Set.of("concept", "kind", "currency", "op", "value"));
        String concept = v.has("concept") ? text(v.get("concept"), IRI, "A fact concept") : null;
        String kind = v.has("kind") ? text(v.get("kind"), Pattern.compile("[A-Z]{1,20}"), "A fact kind") : null;
        if (kind != null && !FACT_KINDS.contains(kind)) {
            throw ShelfException.invalid("A fact kind is one of " + String.join(", ", new java.util.TreeSet<>(FACT_KINDS)) + ".");
        }
        String currency = v.has("currency") ? text(v.get("currency"), CURRENCY, "A fact currency") : null;
        String op = v.path("op").asText("");
        if (!FACT_OPS.contains(op)) {
            throw ShelfException.invalid("A fact op is one of eq, in, exists, lt or gt.");
        }
        List<BigDecimal> nums = new ArrayList<>();
        for (Object o : values(v.get("value"), op, "fact")) {
            if (!(o instanceof BigDecimal b)) {
                throw ShelfException.invalid("A fact value is a number.");
            }
            nums.add(b);
        }
        return new Fact(concept, kind, currency, op, nums);
    }

    private static List<Object> values(JsonNode v, String op, String atom) {
        if (op.equals("exists")) {
            if (v != null && !v.isNull()) {
                throw ShelfException.invalid("A " + atom + " exists takes no value.");
            }
            return List.of();
        }
        if (op.equals("in")) {
            List<Object> out = new ArrayList<>();
            for (JsonNode x : list(v, atom + " in")) {
                out.add(scalar(x, atom));
            }
            return out;
        }
        if (v == null || v.isNull()) {
            throw ShelfException.invalid("A " + atom + " " + op + " needs a value.");
        }
        return List.of(scalar(v, atom));
    }

    private static Object scalar(JsonNode x, String atom) {
        if (x.isTextual()) {
            return clipChecked(x.asText());
        }
        if (x.isNumber()) {
            return x.decimalValue().stripTrailingZeros();
        }
        if (x.isBoolean()) {
            return x.asBoolean();
        }
        throw ShelfException.invalid("A " + atom + " value is a string, a number or true or false.");
    }

    private static List<JsonNode> list(JsonNode v, String what) {
        if (v == null || !v.isArray() || v.isEmpty()) {
            throw ShelfException.invalid("A " + what + " takes a list of values.");
        }
        if (v.size() > MAX_LIST) {
            throw ShelfException.invalid("A " + what + " takes at most " + MAX_LIST + " values.");
        }
        List<JsonNode> out = new ArrayList<>();
        v.forEach(out::add);
        return out;
    }

    private static void fields(JsonNode v, String atom, Set<String> allowed) {
        if (v == null || !v.isObject()) {
            throw ShelfException.invalid("A " + atom + " takes an object.");
        }
        for (Iterator<String> it = v.fieldNames(); it.hasNext();) {
            String f = it.next();
            if (!allowed.contains(f)) {
                throw ShelfException.invalid("A " + atom + " has no field named " + clip(f) + ".");
            }
        }
    }

    private static String text(JsonNode v, Pattern shape, String what) {
        if (v == null || !v.isTextual() || !shape.matcher(v.asText()).matches()) {
            throw ShelfException.invalid(what + " is not well formed.");
        }
        return v.asText();
    }

    private static String clipChecked(String s) {
        if (s.length() > MAX_TEXT) {
            throw ShelfException.invalid("A rule value is at most " + MAX_TEXT + " characters.");
        }
        return s;
    }

    private static Instant instant(JsonNode v) {
        if (v == null || v.isNull()) {
            return null;
        }
        try {
            return Instant.parse(v.asText());
        } catch (DateTimeParseException e) {
            throw ShelfException.invalid("An effectiveBetween time is an ISO-8601 instant.");
        }
    }

    private static String clip(String s) {
        String t = s.length() > 60 ? s.substring(0, 60) + "…" : s;
        return "'" + t + "'";
    }

    // ---- the canonical form --------------------------------------------------------------------------------------------------------

    /**
     * The canonical JSON: fixed key order, no spaces, under nodes by id. Its SHA-256 is {@code rule_sha256}. Refused while an under still
     * holds a Call Number that was not resolved.
     */
    static String canonical(ShelfRule r) {
        StringBuilder sb = new StringBuilder();
        write(sb, r, id -> {
            throw new IllegalStateException("an under node was not resolved");
        }, true);
        return sb.toString();
    }

    /** The form an editor reads: under nodes by their current Call Numbers. */
    static String display(ShelfRule r, Function<UUID, CallNumber> callNumbers) {
        StringBuilder sb = new StringBuilder();
        write(sb, r, callNumbers, false);
        return sb.toString();
    }

    static String sha256(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Every node an under names, by id (after resolving). */
    static List<UUID> nodeIds(ShelfRule r) {
        List<UUID> out = new ArrayList<>();
        walk(r, x -> {
            if (x instanceof Under u) {
                u.nodes().forEach(n -> {
                    if (n.id() != null && !out.contains(n.id())) {
                        out.add(n.id());
                    }
                });
            }
        });
        return out;
    }

    static void walk(ShelfRule r, java.util.function.Consumer<ShelfRule> f) {
        f.accept(r);
        switch (r) {
            case And a -> a.all().forEach(k -> walk(k, f));
            case Or o -> o.any().forEach(k -> walk(k, f));
            case Not n -> walk(n.rule(), f);
            default -> {
            }
        }
    }

    /** The rule with every under node mapped (Call Number to id when compiling). */
    static ShelfRule mapNodes(ShelfRule r, Function<NodeRef, NodeRef> f) {
        return switch (r) {
            case And a -> new And(a.all().stream().map(k -> mapNodes(k, f)).toList());
            case Or o -> new Or(o.any().stream().map(k -> mapNodes(k, f)).toList());
            case Not n -> new Not(mapNodes(n.rule(), f));
            case Under u -> new Under(u.nodes().stream().map(f).toList());
            default -> r;
        };
    }

    private static void write(StringBuilder sb, ShelfRule r, Function<UUID, CallNumber> names, boolean byId) {
        switch (r) {
            case And a -> list(sb, "and", a.all(), names, byId);
            case Or o -> list(sb, "or", o.any(), names, byId);
            case Not n -> {
                sb.append("{\"not\":");
                write(sb, n.rule(), names, byId);
                sb.append('}');
            }
            case Under u -> {
                sb.append("{\"under\":[");
                for (int k = 0; k < u.nodes().size(); k++) {
                    NodeRef n = u.nodes().get(k);
                    sb.append(k == 0 ? "" : ",");
                    if (byId) {
                        if (n.id() == null) {
                            names.apply(null);
                        }
                        sb.append("{\"node\":").append(str(n.id().toString())).append('}');
                    } else {
                        CallNumber cn = n.id() == null ? n.callNumber() : names.apply(n.id());
                        sb.append(cn == null ? "null" : str(cn.toString()));
                    }
                }
                sb.append("]}");
            }
            case Meta m -> {
                sb.append("{\"meta\":{\"source\":").append(str(m.source())).append(",\"key\":").append(str(m.key())).append(",\"op\":").append(str(m.op()));
                value(sb, m.op(), m.values());
                sb.append("}}");
            }
            case Classification c -> {
                sb.append("{\"classification\":[");
                for (int k = 0; k < c.values().size(); k++) {
                    sb.append(k == 0 ? "" : ",").append(str(c.values().get(k)));
                }
                sb.append("]}");
            }
            case Fact f -> {
                sb.append("{\"fact\":{");
                if (f.concept() != null) {
                    sb.append("\"concept\":").append(str(f.concept())).append(',');
                }
                if (f.kind() != null) {
                    sb.append("\"kind\":").append(str(f.kind())).append(',');
                }
                if (f.currency() != null) {
                    sb.append("\"currency\":").append(str(f.currency())).append(',');
                }
                sb.append("\"op\":").append(str(f.op()));
                value(sb, f.op(), List.copyOf(f.values()));
                sb.append("}}");
            }
            case Type t -> sb.append("{\"type\":").append(str(t.classIri())).append('}');
            case ValidatedAgainst v -> sb.append("{\"validatedAgainst\":").append(str(v.ontologyIri())).append('}');
            case EffectiveBetween b -> {
                sb.append("{\"effectiveBetween\":{");
                if (b.from() != null) {
                    sb.append("\"from\":").append(str(b.from().toString())).append(b.to() != null ? "," : "");
                }
                if (b.to() != null) {
                    sb.append("\"to\":").append(str(b.to().toString()));
                }
                sb.append("}}");
            }
        }
    }

    private static void list(StringBuilder sb, String key, List<ShelfRule> kids, Function<UUID, CallNumber> names, boolean byId) {
        sb.append("{\"").append(key).append("\":[");
        for (int k = 0; k < kids.size(); k++) {
            sb.append(k == 0 ? "" : ",");
            write(sb, kids.get(k), names, byId);
        }
        sb.append("]}");
    }

    private static void value(StringBuilder sb, String op, List<?> values) {
        if (op.equals("exists")) {
            return;
        }
        sb.append(",\"value\":");
        if (op.equals("in")) {
            sb.append('[');
            for (int k = 0; k < values.size(); k++) {
                sb.append(k == 0 ? "" : ",").append(scalarJson(values.get(k)));
            }
            sb.append(']');
        } else {
            sb.append(scalarJson(values.getFirst()));
        }
    }

    private static String scalarJson(Object o) {
        return switch (o) {
            case String s -> str(s);
            case BigDecimal b -> b.toPlainString();
            case Boolean b -> b.toString();
            default -> throw new IllegalStateException("not a scalar");
        };
    }

    private static String str(String s) {
        try {
            return JSON.writeValueAsString(s);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
