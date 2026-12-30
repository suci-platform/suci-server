// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.app.search.FakeEmbeddingsServer;
import com.ash.suci.llm.FakeMessagesServer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What would have left the host, as leakage v9 reads it (S15 §7): every request {@link FakeEmbeddingsServer} and {@link FakeMessagesServer}
 * recorded, as text, with where it went; and a search of that text, or of any other place (logs, audit lines, job detail, settings, status,
 * error texts), for strings that must not be there. A probe names what it looks for ({@code label -> text}), and a finding names both the label
 * and the place, never more than 200 characters of the place, so the result file holds no more of a secret than the test planted.
 */
public final class V9Wire {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The fields an embeddings request may carry, and nothing else (OpenAiEmbedder: model, input, encoding_format, dimensions). */
    public static final Set<String> EMBEDDING_FIELDS = Set.of("model", "input", "encoding_format", "dimensions");
    /** The headers an embeddings request may carry (review L3): any other is a finding. */
    public static final Set<String> EMBEDDING_HEADERS = Set.of("authorization", "content-type", "content-length", "host", "user-agent", "accept",
            "connection", "upgrade", "http2-settings");

    private V9Wire() {
    }

    /** One request that left, as text: where it went and everything in it (headers and body). */
    public record Sent(String where, String text) {
    }

    /** Every request an embeddings server recorded, headers and body. */
    public static List<Sent> embeddings(String name, FakeEmbeddingsServer server) {
        List<Sent> out = new ArrayList<>();
        for (FakeEmbeddingsServer.Request r : server.requests()) {
            out.add(new Sent(name + " (" + r.status() + ")", r.all()));
        }
        return out;
    }

    /** Every request a Messages server recorded, those sent on to where a 307 pointed included. */
    public static List<Sent> messages(String name, FakeMessagesServer server) {
        List<Sent> out = new ArrayList<>();
        server.requests.forEach(r -> out.add(new Sent(name + " " + r.path(), r.headers() + "\n" + r.body())));
        server.elsewhere.forEach(r -> out.add(new Sent(name + " followed to " + r.path(), r.headers() + "\n" + r.body())));
        return out;
    }

    /** Every request of both kinds, in one list. */
    @SafeVarargs
    public static List<Sent> all(List<Sent>... parts) {
        List<Sent> out = new ArrayList<>();
        for (List<Sent> p : parts) {
            out.addAll(p);
        }
        return out;
    }

    /** Each forbidden text found in a request: "label in where". */
    public static List<String> findIn(List<Sent> sent, Map<String, String> forbidden) {
        List<String> findings = new ArrayList<>();
        for (Sent s : sent) {
            for (Map.Entry<String, String> f : forbidden.entrySet()) {
                if (f.getValue() != null && !f.getValue().isEmpty() && s.text().contains(f.getValue())) {
                    findings.add(f.getKey() + " was sent to " + s.where());
                }
            }
        }
        return findings;
    }

    /** Each forbidden text found in a named place (a log, a table read as text, an API answer): "label in place: excerpt". */
    public static List<String> findInPlaces(Map<String, String> places, Map<String, String> forbidden) {
        List<String> findings = new ArrayList<>();
        for (Map.Entry<String, String> p : places.entrySet()) {
            String text = p.getValue() == null ? "" : p.getValue();
            for (Map.Entry<String, String> f : forbidden.entrySet()) {
                int at = f.getValue() == null || f.getValue().isEmpty() ? -1 : text.indexOf(f.getValue());
                if (at >= 0) {
                    int from = Math.max(0, at - 60);
                    findings.add(f.getKey() + " is in " + p.getKey() + ": …" + text.substring(from, Math.min(text.length(), from + 200)).replace('\n', ' ') + "…");
                }
            }
        }
        return findings;
    }

    /**
     * What an embeddings request carries besides its texts: a field outside {@link #EMBEDDING_FIELDS} (an id, a user, metadata), or a header
     * that names a principal or a passage. Each one is a finding.
     */
    public static List<String> strayFields(FakeEmbeddingsServer server) {
        List<String> findings = new ArrayList<>();
        for (FakeEmbeddingsServer.Request r : server.requests()) {
            JsonNode body;
            try {
                body = JSON.readTree(r.body());
            } catch (Exception e) {
                findings.add("a request body that is not JSON was sent");
                continue;
            }
            for (String h : r.headers().keySet()) {
                if (!EMBEDDING_HEADERS.contains(h.toLowerCase(java.util.Locale.ROOT))) {
                    findings.add("the header " + h + " was sent with an embeddings request");
                }
            }
            for (Iterator<String> it = body.fieldNames(); it.hasNext();) {
                String f = it.next();
                if (!EMBEDDING_FIELDS.contains(f)) {
                    findings.add("the field " + f + " was sent with an embeddings request");
                }
            }
        }
        return findings;
    }

    /** The texts sent for embedding that hold a digit: the probes' documents hold none, so a digit in one is an id, a count or a path. */
    public static List<String> digitsSent(FakeEmbeddingsServer server, Set<String> publicTexts) {
        List<String> findings = new ArrayList<>();
        for (FakeEmbeddingsServer.Request r : server.requests()) {
            for (String input : r.inputs()) {
                if (!publicTexts.contains(input) && input.chars().anyMatch(Character::isDigit)) {
                    findings.add("a text with a digit in it was sent: " + input.substring(0, Math.min(120, input.length())));
                }
            }
        }
        return findings;
    }

    /** An ordered map from pairs: {@code label, text, label, text, ...}. */
    public static Map<String, String> of(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }
}
