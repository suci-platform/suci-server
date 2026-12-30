// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed.hosted;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a hosted embedding model is (design §2): its canonical JSON, and that document's SHA-256, which is {@code embed_models.sha256} and the
 * hash every {@code Pin} of the model carries. The endpoint is not part of it, so a bank that moves its gateway does not re-embed; the host is
 * written to every audit record instead.
 *
 * <pre>
 * {"kind":"hosted","protocol":"openai-embeddings/1","family":"azure-openai","model":"text-embedding-3-small","revision":"1",
 *  "dimensions":512,"sendDimensions":true,"normalise":"client","queryPrefix":"","passagePrefix":"","maxInputChars":8000,"rounding":"fp16"}
 * </pre>
 *
 * <p>Canonical: keys sorted, no white space, UTF-8, numbers as written. PostgreSQL's {@code jsonb} reorders keys and adds spaces, so the hash is
 * always taken over {@link #canonical(String)} of what is read back, never over the column's text. The {@code search.model.add} proposal
 * computes the hash with the same method.
 *
 * @param family        who serves it ({@code openai}, {@code azure-openai}, a gateway's name, {@code vllm}): for people, not for code
 * @param model         the name sent in each request
 * @param revision      what the operator declares (a deployment's model version, a gateway's release)
 * @param sendDimensions whether {@code dimensions} is sent in the request (models that can shorten their vectors)
 * @param queryPrefix   put before a query (E5-style models: {@code "query: "})
 * @param passagePrefix put before a passage
 * @param maxInputChars a text longer than this (prefix included) is cut and counted in {@code truncated}
 * @param canonical     the canonical JSON
 * @param sha256        its SHA-256, lower-case hex
 */
public record HostedIdentity(String protocol, String family, String model, String revision, int dimensions, boolean sendDimensions, String queryPrefix,
        String passagePrefix, int maxInputChars, String canonical, String sha256) {

    /** The one protocol built (S15): OpenAI-compatible {@code POST /v1/embeddings}. */
    public static final String OPENAI = "openai-embeddings/1";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> KEYS = Set.of("kind", "protocol", "family", "model", "revision", "dimensions", "sendDimensions", "normalise",
            "queryPrefix", "passagePrefix", "maxInputChars", "rounding");

    /** Reads an identity (as written, or as {@code jsonb} gives it back) and refuses, in one sentence, anything Sūci cannot run faithfully. */
    public static HostedIdentity parse(String json) {
        JsonNode n;
        try {
            n = JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("A hosted model's identity is not JSON.");
        }
        if (n == null || !n.isObject()) {
            throw new IllegalArgumentException("A hosted model's identity is a JSON object.");
        }
        for (Iterator<String> it = n.fieldNames(); it.hasNext();) {
            String k = it.next();
            if (!KEYS.contains(k)) {
                throw new IllegalArgumentException("A hosted model's identity has no field " + k + ".");
            }
        }
        if (!"hosted".equals(text(n, "kind", null))) {
            throw new IllegalArgumentException("A hosted model's identity says kind hosted.");
        }
        String protocol = text(n, "protocol", null);
        if (!OPENAI.equals(protocol)) {
            throw new IllegalArgumentException("A hosted model's protocol is " + OPENAI + ", the one this server speaks.");
        }
        String model = text(n, "model", null);
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("A hosted model's identity names the model.");
        }
        JsonNode d = n.get("dimensions");
        if (d == null || !d.canConvertToInt() || !d.isIntegralNumber() || d.intValue() < 128 || d.intValue() > 2000) {
            throw new IllegalArgumentException("A hosted model has 128 to 2,000 dimensions.");
        }
        if (!"client".equals(text(n, "normalise", "client"))) {
            throw new IllegalArgumentException("A hosted model's vectors are normalised by Sūci (normalise: client).");
        }
        if (!"fp16".equals(text(n, "rounding", "fp16"))) {
            throw new IllegalArgumentException("A hosted model's vectors are rounded to 16-bit floats (rounding: fp16).");
        }
        JsonNode m = n.get("maxInputChars");
        int maxChars = m == null ? 8000 : m.isIntegralNumber() && m.canConvertToInt() ? m.intValue() : -1;
        if (maxChars < 128 || maxChars > 1_000_000) {            // 128: longer than every canary sentence, so the canary is never cut
            throw new IllegalArgumentException("A hosted model's maxInputChars is a whole number from 128 to 1,000,000.");
        }
        JsonNode sd = n.get("sendDimensions");
        if (sd != null && !sd.isBoolean()) {
            throw new IllegalArgumentException("A hosted model's sendDimensions is true or false.");
        }
        String canonical = canonical(json);
        return new HostedIdentity(protocol, text(n, "family", ""), model, text(n, "revision", ""), d.intValue(), sd != null && sd.booleanValue(),
                text(n, "queryPrefix", ""), text(n, "passagePrefix", ""), maxChars, canonical, sha256(canonical));
    }

    /** The canonical form of a JSON document: object keys sorted, no white space, UTF-8; arrays and numbers as they are. */
    public static String canonical(String json) {
        try {
            return JSON.writeValueAsString(sorted(JSON.readTree(json)));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("A hosted model's identity is not JSON.");
        }
    }

    /** The SHA-256 of a text's UTF-8 bytes, lower-case hex. */
    public static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every JDK", e);
        }
    }

    /** The prefix a text of this kind gets. */
    public String prefix(boolean query) {
        return query ? queryPrefix : passagePrefix;
    }

    private static JsonNode sorted(JsonNode n) {
        if (n.isObject()) {
            List<String> keys = new ArrayList<>();
            n.fieldNames().forEachRemaining(keys::add);
            keys.sort(null);
            ObjectNode o = JsonNodeFactory.instance.objectNode();
            for (String k : keys) {
                o.set(k, sorted(n.get(k)));
            }
            return o;
        }
        if (n.isArray()) {
            ArrayNode a = JsonNodeFactory.instance.arrayNode();
            n.forEach(e -> a.add(sorted(e)));
            return a;
        }
        return n;
    }

    private static String text(JsonNode n, String key, String dflt) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) {
            return dflt;
        }
        if (!v.isTextual()) {
            throw new IllegalArgumentException("A hosted model's " + key + " is a string.");
        }
        return v.textValue();
    }

    /** The identity's fields as a map (for a status page or a proposal screen); never a key, never an endpoint. */
    public Map<String, Object> facts() {
        return Map.of("protocol", protocol, "family", family, "model", model, "revision", revision, "dimensions", dimensions, "sha256", sha256);
    }
}
