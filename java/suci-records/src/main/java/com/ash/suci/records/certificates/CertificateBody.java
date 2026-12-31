// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.certificates;

import com.ash.suci.records.RecordsVocabulary;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * A certificate's signed body: canonical JSON (keys sorted at every level, no spaces, every character outside printable ASCII escaped), so
 * the same certificate always gives the same bytes and a verifier rebuilds nothing. It holds exactly what §5 lists and the schema's
 * certificate_body_ok admits: never a title, any text or any hash of content. The checks here refuse early what the schema refuses anyway: a
 * removed kind that names text or a hash, and any value with a run of 32 hex digits or 43 base64 characters. Pure.
 */
public final class CertificateBody {

    /** The purpose label certificates are signed under (a signature for one purpose is never valid for another). */
    public static final String PURPOSE = "suci-certificate/1";

    private static final Pattern KIND = Pattern.compile("^[a-z][a-zA-Z0-9]{0,31}$");
    private static final Pattern FORBIDDEN_KIND = Pattern.compile("(?i).*(title|text|hash|sha|digest|content|passage|body).*");
    private static final Pattern HASH_LIKE = Pattern.compile(".*([0-9A-Fa-f]{32,}|[A-Za-z0-9+/_-]{43,}).*", Pattern.DOTALL);
    /** What the hash rule never reads (B1): the Call Number (pinned to the card) and the three seats (each a principal). */
    private static final Set<String> NAMES = Set.of("callNumber", "decidedBy", "approvedBy", "destroyedBy");
    private static final Set<String> SCHEDULE_KEYS = Set.of("code", "version", "citation");
    private static final Set<String> ERASURE_KEYS = Set.of("requestId", "basis");

    private CertificateBody() {
    }

    /** The canonical JSON of {@code c}. Refuses (IllegalArgumentException, one sentence) what a certificate may not hold. */
    public static String canonical(Certificate c) {
        Map<String, Object> m = new TreeMap<>();
        m.put("v", 1L);
        m.put("certificateId", c.id().toString());
        m.put("cardId", c.cardId().toString());
        m.put("callNumber", c.callNumber().toString());
        m.put("edition", (long) c.edition());
        if (c.keyId() != null) {
            m.put("keyId", c.keyId());
        }
        if (c.keyWipedAt() != null) {
            m.put("keyWipedAt", instant(c.keyWipedAt()));
        }
        m.put("at", instant(c.at()));
        m.put("basis", c.basis());
        if ("SCHEDULE".equals(c.basis())) {
            Map<String, Object> s = new TreeMap<>();
            for (Map.Entry<String, String> e : c.detail().entrySet()) {
                if (!SCHEDULE_KEYS.contains(e.getKey())) {
                    throw new IllegalArgumentException("A schedule on a certificate names its code, version and citation only.");
                }
                s.put(e.getKey(), e.getKey().equals("version") ? (Object) Long.parseLong(e.getValue()) : e.getValue());
            }
            m.put("schedule", s);
        } else {
            Map<String, Object> s = new TreeMap<>();
            for (Map.Entry<String, String> e : c.detail().entrySet()) {
                if (!ERASURE_KEYS.contains(e.getKey())) {
                    throw new IllegalArgumentException("An erasure on a certificate names its request and basis only.");
                }
                s.put(e.getKey(), e.getValue());
            }
            m.put("erasure", s);
        }
        put(m, "decidedBy", c.decidedBy());
        put(m, "approvedBy", c.approvedBy());
        put(m, "destroyedBy", c.destroyedBy());
        Map<String, Object> removed = new TreeMap<>();
        for (Map.Entry<String, Long> e : c.removed().entrySet()) {
            if (!KIND.matcher(e.getKey()).matches() || FORBIDDEN_KIND.matcher(e.getKey()).matches() || e.getValue() == null || e.getValue() < 0) {
                throw new IllegalArgumentException("A removed kind is a short name, such as chunks, with a count.");
            }
            removed.put(e.getKey(), e.getValue());
        }
        m.put("removed", removed);
        m.put("limits", RecordsVocabulary.CERTIFICATE_LIMITS);
        StringBuilder b = new StringBuilder();
        write(b, m);
        return b.toString();
    }

    /** The instant as a certificate writes it: ISO 8601 in UTC, the fraction as long as it needs. */
    public static String instant(Instant t) {
        return DateTimeFormatter.ISO_INSTANT.format(t);
    }

    private static void put(Map<String, Object> m, String key, String value) {
        if (value != null) {
            m.put(key, value);
        }
    }

    /** Whether a string could carry a hash: 32 hex digits or 43 base64 characters in a row, as certificate_body_ok reads it. */
    public static boolean hashLike(String s) {
        return s != null && HASH_LIKE.matcher(s).matches();
    }

    private static void write(StringBuilder b, Object v) {
        write(b, v, true);
    }

    @SuppressWarnings("unchecked")
    private static void write(StringBuilder b, Object v, boolean hashRule) {
        if (v instanceof Map<?, ?> map) {
            b.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : new TreeMap<>((Map<String, Object>) map).entrySet()) {
                if (!first) {
                    b.append(',');
                }
                first = false;
                string(b, e.getKey());
                b.append(':');
                write(b, e.getValue(), !NAMES.contains(e.getKey()));
            }
            b.append('}');
        } else if (v instanceof Long || v instanceof Integer) {
            b.append(v);
        } else if (v instanceof String s) {
            if (hashRule && HASH_LIKE.matcher(s).matches()) {
                throw new IllegalArgumentException("A certificate holds nothing that could be a hash.");
            }
            string(b, s);
        } else {
            throw new IllegalArgumentException("A certificate holds names, numbers and times only.");
        }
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

    /** The detail of a schedule basis, as {@link Certificate#detail()} keeps it. */
    public static Map<String, String> schedule(String code, int version, String citation) {
        Map<String, String> d = new LinkedHashMap<>();
        d.put("code", code);
        d.put("version", Integer.toString(version));
        d.put("citation", citation);
        return d;
    }

    /** The detail of an erasure basis. */
    public static Map<String, String> erasure(String requestId, String basis) {
        Map<String, String> d = new LinkedHashMap<>();
        d.put("requestId", requestId);
        d.put("basis", basis);
        return d;
    }
}
