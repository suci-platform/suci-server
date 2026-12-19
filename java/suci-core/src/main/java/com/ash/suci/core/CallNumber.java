// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A Call Number: where a thing lives in the library, written as an LDAP distinguished name (RFC 4514), most specific first, such as
 * {@code cn=Basel III,ou=Credit Risk,o=Bank}. It is stored as a PostgreSQL {@code ltree} path, root first ({@code Bank.Credit_20Risk.Basel_20III}),
 * so that "everything under a Stack" is one indexed query ({@code path <@ 'Bank.Credit_20Risk'}).
 *
 * <p>Rules (F-DIR-01): attribute types are case-insensitive and kept in lower case; values keep their case; an RDN has exactly one
 * attribute (no {@code +}); an empty name is refused. The ltree label of a value is reversible: letters and digits stay, every other
 * UTF-8 byte (and {@code _}) is written {@code _hh}.
 */
public record CallNumber(List<Rdn> rdns) {

    /** One part of the name: an attribute type and its value. */
    public record Rdn(String type, String value) {
        public Rdn {
            if (type == null || !type.matches("[A-Za-z][A-Za-z0-9-]*")) {
                throw new CallNumberException("bad attribute type: " + type);
            }
            if (value == null || value.isEmpty()) {
                throw new CallNumberException("empty value for " + type);
            }
            if (value.chars().anyMatch(ch -> Character.isISOControl(ch) || ch == '\u2028' || ch == '\u2029' || (ch >= '\u202A' && ch <= '\u202E')
                    || (ch >= '\u2066' && ch <= '\u2069'))) {
                // no control characters (NUL ends a string in some systems) and no bidirectional overrides (a name that reads as another)
                throw new CallNumberException("a name may not hold control or direction characters: " + type);
            }
            type = type.toLowerCase(Locale.ROOT);
        }

        @Override
        public String toString() {
            return type + "=" + escape(value);
        }
    }

    /** PostgreSQL ltree allows at most this many characters in a label (PostgreSQL 16 and later). */
    public static final int MAX_LABEL = 1000;

    public CallNumber {
        if (rdns == null || rdns.isEmpty()) {
            throw new CallNumberException("a Call Number has at least one part");
        }
        rdns = List.copyOf(rdns);
        for (Rdn r : rdns) {
            if (label(r.value()).length() > MAX_LABEL) {
                throw new CallNumberException("value too long for an ltree label: " + r);
            }
        }
    }

    /** Parses a distinguished name (RFC 4514 escapes: backslash and a special character, or backslash and two hex digits). */
    public static CallNumber parse(String dn) {
        if (dn == null || dn.isBlank()) {
            throw new CallNumberException("empty Call Number");
        }
        List<Rdn> out = new ArrayList<>();
        int i = 0;
        int n = dn.length();
        while (i < n) {
            int eq = dn.indexOf('=', i);
            if (eq < 0) {
                throw new CallNumberException("missing '=' at " + i + " in: " + dn);
            }
            String type = dn.substring(i, eq).strip();
            var bytes = new java.io.ByteArrayOutputStream();
            int j = eq + 1;
            int lastNonSpace = -1;          // bytes length after the last significant character (trailing spaces are not part of a value)
            while (j < n && dn.charAt(j) == ' ') {
                j++;                        // leading spaces are not part of a value either
            }
            for (; j < n; j++) {
                char c = dn.charAt(j);
                if (c == ',' || c == ';') {
                    break;
                }
                if (c == '+') {
                    throw new CallNumberException("multi-valued RDNs are not Call Numbers: " + dn);
                }
                if (c == '\\') {
                    if (j + 1 >= n) {
                        throw new CallNumberException("dangling escape in: " + dn);
                    }
                    char d = dn.charAt(j + 1);
                    if (isHex(d) && j + 2 < n && isHex(dn.charAt(j + 2))) {
                        bytes.write(Integer.parseInt(dn.substring(j + 1, j + 3), 16));
                        j += 2;
                    } else if (",+\"\\<>;=# ".indexOf(d) >= 0) {
                        bytes.write(d);
                        j += 1;
                    } else {
                        throw new CallNumberException("bad escape '\\" + d + "' in: " + dn);
                    }
                    lastNonSpace = bytes.size();
                } else if ("\"<>".indexOf(c) >= 0) {
                    throw new CallNumberException("'" + c + "' must be escaped in: " + dn);
                } else {
                    bytes.writeBytes(String.valueOf(c).getBytes(StandardCharsets.UTF_8));
                    if (c != ' ') {
                        lastNonSpace = bytes.size();
                    }
                }
            }
            byte[] b = bytes.toByteArray();
            String value = new String(b, 0, Math.max(lastNonSpace, 0), StandardCharsets.UTF_8);
            out.add(new Rdn(type, value));
            if (j < n) {
                j++;                        // past the separator
                if (j >= n) {
                    throw new CallNumberException("trailing separator in: " + dn);
                }
            }
            i = j;
        }
        return new CallNumber(out);
    }

    /** Builds a Call Number from its ltree path and the attribute types, root first (the inverse of {@link #ltree()}). */
    public static CallNumber fromLtree(String path, List<String> typesRootFirst) {
        String[] labels = path.split("\\.");
        if (labels.length != typesRootFirst.size()) {
            throw new CallNumberException("path has " + labels.length + " labels, " + typesRootFirst.size() + " types given");
        }
        List<Rdn> out = new ArrayList<>();
        for (int k = labels.length - 1; k >= 0; k--) {
            out.add(new Rdn(typesRootFirst.get(k), unlabel(labels[k])));
        }
        return new CallNumber(out);
    }

    /** The canonical text: lower-case types, minimal escapes, no spaces around separators. Equal Call Numbers have equal text. */
    @Override
    public String toString() {
        return String.join(",", rdns.stream().map(Rdn::toString).toList());
    }

    /** The ltree path, root first. */
    public String ltree() {
        StringBuilder sb = new StringBuilder();
        for (int k = rdns.size() - 1; k >= 0; k--) {
            if (!sb.isEmpty()) {
                sb.append('.');
            }
            sb.append(label(rdns.get(k).value()));
        }
        return sb.toString();
    }

    /** The attribute types, root first (stored beside the path so the name can be rebuilt). */
    public List<String> typesRootFirst() {
        return rdns.reversed().stream().map(Rdn::type).toList();
    }

    public int depth() {
        return rdns.size();
    }

    /** The containing node, or null at the root. */
    public CallNumber parent() {
        return rdns.size() == 1 ? null : new CallNumber(rdns.subList(1, rdns.size()));
    }

    /** A child of this node. */
    public CallNumber child(String type, String value) {
        List<Rdn> out = new ArrayList<>();
        out.add(new Rdn(type, value));
        out.addAll(rdns);
        return new CallNumber(out);
    }

    /** True when this node is {@code other} or contains it. */
    public boolean contains(CallNumber other) {
        int d = other.rdns.size() - rdns.size();
        return d >= 0 && other.rdns.subList(d, other.rdns.size()).equals(rdns);
    }

    /** The reversible ltree label of a value. */
    static String label(String value) {
        StringBuilder sb = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int u = b & 0xff;
            if ((u >= 'a' && u <= 'z') || (u >= 'A' && u <= 'Z') || (u >= '0' && u <= '9')) {
                sb.append((char) u);
            } else {
                sb.append('_').append(Character.forDigit(u >> 4, 16)).append(Character.forDigit(u & 15, 16));
            }
        }
        return sb.toString();
    }

    static String unlabel(String label) {
        var out = new java.io.ByteArrayOutputStream();
        for (int k = 0; k < label.length(); k++) {
            char c = label.charAt(k);
            if (c == '_') {
                if (k + 2 >= label.length() || !isHex(label.charAt(k + 1)) || !isHex(label.charAt(k + 2))) {
                    throw new CallNumberException("bad label: " + label);
                }
                out.write(Integer.parseInt(label.substring(k + 1, k + 3), 16));
                k += 2;
            } else if (Character.isLetterOrDigit(c) && c < 128) {
                out.write(c);
            } else {
                throw new CallNumberException("bad label: " + label);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static boolean isHex(char c) {
        return Character.digit(c, 16) >= 0;
    }

    /** RFC 4514 escaping for the canonical text. */
    static String escape(String v) {
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < v.length(); k++) {
            char c = v.charAt(k);
            boolean edgeSpace = c == ' ' && (k == 0 || k == v.length() - 1);
            if (",+\"\\<>;=".indexOf(c) >= 0 || edgeSpace || (c == '#' && k == 0)) {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }
}
