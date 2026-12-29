// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import com.ash.suci.graph.model.Term;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the SPARQL 1.1 Query Results JSON Format ({@code application/sparql-results+json}) with no library: the plugin carries none, so
 * its class loader has nothing to clash with. A malformed answer is refused with {@link Malformed}, whose message never quotes the answer.
 */
final class ResultsJson {

    /** The rows of a SELECT, each a variable-to-term map without the unbound ones. */
    record Select(List<String> vars, List<Map<String, Term>> rows) {
    }

    /** The answer could not be read as SPARQL JSON results. */
    static final class Malformed extends RuntimeException {
        Malformed(String message) {
            super(message);
        }
    }

    private ResultsJson() {
    }

    static Select select(byte[] body) {
        Object root = new Parser(new String(body, StandardCharsets.UTF_8)).document();
        Map<String, Object> top = object(root, "the answer");
        Map<String, Object> head = object(top.get("head"), "head");
        List<String> vars = new ArrayList<>();
        Object v = head.get("vars");
        if (v != null) {
            for (Object name : array(v, "head.vars")) {
                vars.add(string(name, "a variable name"));
            }
        }
        Map<String, Object> results = object(top.get("results"), "results");
        List<Map<String, Term>> rows = new ArrayList<>();
        for (Object b : array(results.get("bindings"), "results.bindings")) {
            Map<String, Term> row = new HashMap<>();
            for (Map.Entry<String, Object> e : object(b, "a binding").entrySet()) {
                row.put(e.getKey(), term(object(e.getValue(), "a term")));
            }
            rows.add(row);
        }
        return new Select(vars, rows);
    }

    static boolean ask(byte[] body) {
        Map<String, Object> top = object(new Parser(new String(body, StandardCharsets.UTF_8)).document(), "the answer");
        if (!(top.get("boolean") instanceof Boolean b)) {
            throw new Malformed("The graph store's answer to an ASK has no boolean.");
        }
        return b;
    }

    private static Term term(Map<String, Object> t) {
        String type = string(t.get("type"), "a term's type");
        String value = string(t.get("value"), "a term's value");
        return switch (type) {
            case "uri" -> new Term.Iri(value);
            case "bnode" -> new Term.BlankNode(value.isEmpty() ? "b" : value);
            case "literal", "typed-literal" -> {
                Object lang = t.get("xml:lang");
                Object dt = t.get("datatype");
                if (lang != null) {
                    yield new Term.Literal(value, Term.Literal.LANG_STRING, string(lang, "a language tag"));
                }
                yield new Term.Literal(value, dt == null ? Term.Literal.XSD_STRING : new Term.Iri(string(dt, "a datatype")), null);
            }
            default -> throw new Malformed("The graph store answered a term of a kind Sūci does not read.");
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object o, String what) {
        if (o instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        throw new Malformed("The graph store's answer has no " + what + ".");
    }

    @SuppressWarnings("unchecked")
    private static List<Object> array(Object o, String what) {
        if (o instanceof List<?> l) {
            return (List<Object>) l;
        }
        throw new Malformed("The graph store's answer has no " + what + ".");
    }

    private static String string(Object o, String what) {
        if (o instanceof String s) {
            return s;
        }
        throw new Malformed("The graph store's answer has no " + what + ".");
    }

    /** A small JSON parser: objects, arrays, strings, numbers (kept as text), true, false, null. */
    private static final class Parser {
        private final String s;
        private int i;
        private int depth;

        Parser(String s) {
            this.s = s;
        }

        Object document() {
            Object v = value();
            space();
            if (i != s.length()) {
                throw bad();
            }
            return v;
        }

        private Object value() {
            space();
            if (i >= s.length()) {
                throw bad();
            }
            char c = s.charAt(i);
            return switch (c) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> word("true", Boolean.TRUE);
                case 'f' -> word("false", Boolean.FALSE);
                case 'n' -> word("null", null);
                default -> number();
            };
        }

        private Map<String, Object> object() {
            enter();
            i++;
            Map<String, Object> out = new LinkedHashMap<>();
            space();
            if (peek() == '}') {
                i++;
                depth--;
                return out;
            }
            while (true) {
                space();
                if (peek() != '"') {
                    throw bad();
                }
                String k = string();
                space();
                expect(':');
                out.put(k, value());
                space();
                char c = next();
                if (c == '}') {
                    depth--;
                    return out;
                }
                if (c != ',') {
                    throw bad();
                }
            }
        }

        private List<Object> array() {
            enter();
            i++;
            List<Object> out = new ArrayList<>();
            space();
            if (peek() == ']') {
                i++;
                depth--;
                return out;
            }
            while (true) {
                out.add(value());
                space();
                char c = next();
                if (c == ']') {
                    depth--;
                    return out;
                }
                if (c != ',') {
                    throw bad();
                }
            }
        }

        private String string() {
            i++;
            StringBuilder out = new StringBuilder();
            while (true) {
                char c = next();
                if (c == '"') {
                    return out.toString();
                }
                if (c == '\\') {
                    char e = next();
                    switch (e) {
                        case '"', '\\', '/' -> out.append(e);
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case 'u' -> {
                            if (i + 4 > s.length()) {
                                throw bad();
                            }
                            try {
                                out.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            } catch (NumberFormatException x) {
                                throw bad();
                            }
                            i += 4;
                        }
                        default -> throw bad();
                    }
                } else if (c < 0x20) {
                    throw bad();
                } else {
                    out.append(c);
                }
            }
        }

        private String number() {
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
            if (start == i) {
                throw bad();
            }
            return s.substring(start, i);
        }

        private Object word(String w, Object v) {
            if (!s.startsWith(w, i)) {
                throw bad();
            }
            i += w.length();
            return v;
        }

        private void enter() {
            if (++depth > 64) {
                throw bad();
            }
        }

        private void space() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }

        private char peek() {
            return i < s.length() ? s.charAt(i) : '\0';
        }

        private char next() {
            if (i >= s.length()) {
                throw bad();
            }
            return s.charAt(i++);
        }

        private void expect(char c) {
            if (next() != c) {
                throw bad();
            }
        }

        private static Malformed bad() {
            return new Malformed("The graph store's answer is not SPARQL JSON results.");
        }
    }
}
