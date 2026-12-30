// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.store;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * A change's payload as the records lane writes it: one flat JSON object of strings (and nulls), as the change store keeps it
 * ({@code jsonb::text}). Reads what PostgreSQL prints and what {@link #of} writes; anything else is refused in one sentence.
 */
public final class Payload {

    private Payload() {
    }

    /** {@code {"k":"v",...}} from alternating keys and values; a null value is left out. */
    public static String of(String... keysAndValues) {
        if (keysAndValues.length % 2 != 0) {
            throw new IllegalArgumentException("a payload is keys and values");
        }
        Map<String, String> m = new TreeMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            if (keysAndValues[i + 1] != null) {
                m.put(keysAndValues[i], keysAndValues[i + 1]);
            }
        }
        StringBuilder b = new StringBuilder("{");
        for (Map.Entry<String, String> e : m.entrySet()) {
            if (b.length() > 1) {
                b.append(',');
            }
            quote(b, e.getKey());
            b.append(':');
            quote(b, e.getValue());
        }
        return b.append('}').toString();
    }

    /** The object's string values by key (a JSON null is a missing key). */
    public static Map<String, String> read(String json) {
        Map<String, String> out = new LinkedHashMap<>();
        if (json == null) {
            throw new IllegalArgumentException("the change's payload is missing");
        }
        Cursor c = new Cursor(json);
        c.skip();
        c.expect('{');
        c.skip();
        if (c.peek() == '}') {
            c.i++;
            return out;
        }
        while (true) {
            c.skip();
            String k = c.string();
            c.skip();
            c.expect(':');
            c.skip();
            String v;
            if (json.startsWith("null", c.i)) {
                c.i += 4;
                v = null;
            } else {
                v = c.string();
            }
            if (v != null) {
                out.put(k, v);
            }
            c.skip();
            char n = c.next();
            if (n == '}') {
                break;
            }
            if (n != ',') {
                throw new IllegalArgumentException("the change's payload is not a flat object of strings");
            }
        }
        return out;
    }

    /** A value that must be there. */
    public static String need(Map<String, String> p, String key) {
        String v = p.get(key);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("the change's payload has no " + key);
        }
        return v;
    }

    private static void quote(StringBuilder b, String s) {
        b.append('"');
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
        b.append('"');
    }

    private static final class Cursor {
        final String s;
        int i;

        Cursor(String s) {
            this.s = s;
        }

        void skip() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }

        char peek() {
            if (i >= s.length()) {
                throw new IllegalArgumentException("the change's payload ends too soon");
            }
            return s.charAt(i);
        }

        char next() {
            char ch = peek();
            i++;
            return ch;
        }

        void expect(char ch) {
            if (next() != ch) {
                throw new IllegalArgumentException("the change's payload is not a flat object of strings");
            }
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
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'u' -> {
                        if (i + 4 > s.length()) {
                            throw new IllegalArgumentException("the change's payload ends too soon");
                        }
                        b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                    }
                    default -> throw new IllegalArgumentException("the change's payload is not a flat object of strings");
                }
            }
        }
    }
}
