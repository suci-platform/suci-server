// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.trust.sign;

import java.util.Map;
import java.util.TreeMap;

/**
 * Canonical JSON for what is signed: one object of strings, whole numbers, booleans and nulls; keys sorted, no spaces, every non-ASCII
 * and control character escaped. The same fields always give the same bytes, so a verifier can rebuild what was signed.
 */
public final class Canonical {

    private Canonical() {
    }

    public static String json(Map<String, ?> fields) {
        StringBuilder b = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, ?> e : new TreeMap<>(fields).entrySet()) {
            if (!first) {
                b.append(',');
            }
            first = false;
            string(b, e.getKey());
            b.append(':');
            Object v = e.getValue();
            if (v == null) {
                b.append("null");
            } else if (v instanceof Boolean || v instanceof Integer || v instanceof Long) {
                b.append(v);
            } else if (v instanceof CharSequence s) {
                string(b, s.toString());
            } else {
                throw new IllegalArgumentException("a signed field is a string, a whole number, a boolean or null: " + e.getKey());
            }
        }
        return b.append('}').toString();
    }

    private static void string(StringBuilder b, String s) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                b.append('\\').append(c);
            } else if (c < 0x20 || c > 0x7e) {
                b.append(String.format("\\u%04x", (int) c));
            } else {
                b.append(c);
            }
        }
        b.append('"');
    }
}
