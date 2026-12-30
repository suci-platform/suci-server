// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The flat JSON objects maker-checker payloads are made of (string, boolean, number or null values), read and written without a JSON
 * library: this module has none, and a payload is ours, so anything nested or malformed is refused rather than guessed at.
 */
public final class FlatJson {

    private FlatJson() {
    }

    /** Reads {@code {"k": value, ...}}; values are String, Boolean, a number as its text, or null. */
    public static Map<String, Object> read(String json) {
        if (json == null) {
            throw new IllegalArgumentException("the change has no payload");
        }
        Reader r = new Reader(json);
        Map<String, Object> out = new LinkedHashMap<>();
        r.skip();
        r.expect('{');
        r.skip();
        if (r.peek() == '}') {
            r.i++;
        } else {
            while (true) {
                r.skip();
                String key = r.string();
                r.skip();
                r.expect(':');
                r.skip();
                out.put(key, r.value());
                r.skip();
                char ch = r.next();
                if (ch == '}') {
                    break;
                }
                if (ch != ',') {
                    throw new IllegalArgumentException("the change's payload is not a flat JSON object");
                }
            }
        }
        r.skip();
        if (r.i != json.length()) {
            throw new IllegalArgumentException("the change's payload is not a flat JSON object");
        }
        return out;
    }

    public static String text(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? null : v.toString();
    }

    public static String quote(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        b.append(String.format("\\u%04x", (int) ch));
                    } else {
                        b.append(ch);
                    }
                }
            }
        }
        return b.append('"').toString();
    }

    /** {@code ["a","b"]} */
    public static String array(Collection<String> items) {
        StringBuilder b = new StringBuilder("[");
        for (String s : items) {
            if (b.length() > 1) {
                b.append(',');
            }
            b.append(quote(s));
        }
        return b.append(']').toString();
    }

    /** An object from alternating keys and already-encoded JSON values. */
    public static String object(String... keysAndJson) {
        StringBuilder b = new StringBuilder("{");
        for (int i = 0; i < keysAndJson.length; i += 2) {
            if (i > 0) {
                b.append(',');
            }
            b.append(quote(keysAndJson[i])).append(':').append(keysAndJson[i + 1]);
        }
        return b.append('}').toString();
    }

    private static final class Reader {
        final String s;
        int i;

        Reader(String s) {
            this.s = s;
        }

        char peek() {
            if (i >= s.length()) {
                throw new IllegalArgumentException("the change's payload is not a flat JSON object");
            }
            return s.charAt(i);
        }

        char next() {
            char ch = peek();
            i++;
            return ch;
        }

        void skip() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }

        void expect(char ch) {
            if (next() != ch) {
                throw new IllegalArgumentException("the change's payload is not a flat JSON object");
            }
        }

        Object value() {
            char ch = peek();
            if (ch == '"') {
                return string();
            }
            for (String word : new String[] {"true", "false", "null"}) {
                if (s.startsWith(word, i)) {
                    i += word.length();
                    return word.equals("null") ? null : Boolean.valueOf(word);
                }
            }
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
            if (start == i) {
                throw new IllegalArgumentException("the change's payload is not a flat JSON object");
            }
            return s.substring(start, i);
        }

        String string() {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (true) {
                char ch = next();
                if (ch == '"') {
                    return b.toString();
                }
                if (ch != '\\') {
                    b.append(ch);
                    continue;
                }
                char e = next();
                switch (e) {
                    case '"', '\\', '/' -> b.append(e);
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        if (i + 4 > s.length()) {
                            throw new IllegalArgumentException("the change's payload is not a flat JSON object");
                        }
                        b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                    }
                    default -> throw new IllegalArgumentException("the change's payload is not a flat JSON object");
                }
            }
        }
    }
}
