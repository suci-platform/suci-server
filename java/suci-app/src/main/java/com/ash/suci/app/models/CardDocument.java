// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import com.ash.suci.llm.Hashes;
import com.ash.suci.ml.lock.ModelsLock;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A model card as written: strict fields, its {@code models.lock} entry checked by the server's own lock reader, and the canonical JSON whose
 * SHA-256 an exam and an approval name. The version is part of it, so each version has its own hash and needs its own exam.
 */
public record CardDocument(String model, String kind, String lockEntryJson, String lockEntrySha256, String modelSha256, String intendedUse,
        String outOfScopeUse, String limits, String trainingData, String riskTier, String owner, String monitoring, String humanOversight,
        List<String> languages, List<String> usages) {

    public CardDocument {
        languages = languages == null ? null : List.copyOf(languages);
        usages = usages == null ? null : List.copyOf(usages);
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_TEXT = 4000;
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");
    private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");
    private static final List<String> TEXTS = List.of("intendedUse", "outOfScopeUse", "limits", "trainingData", "owner", "monitoring", "humanOversight");
    private static final Set<String> FIELDS = Set.of("model", "kind", "lockEntry", "intendedUse", "outOfScopeUse", "limits", "trainingData", "riskTier",
            "owner", "monitoring", "humanOversight", "languages", "usages");
    private static final List<String> USAGES = List.of("EXTRACT", "ANSWER");
    private static final Pattern LANGUAGE = Pattern.compile("^[a-z]{2}$");

    /** Refuses with IllegalArgumentException, one sentence. */
    public static CardDocument parse(JsonNode n) {
        if (n == null || !n.isObject()) {
            throw new IllegalArgumentException("A model card is a JSON object.");
        }
        n.fieldNames().forEachRemaining(f -> {
            if (!FIELDS.contains(f)) {
                throw new IllegalArgumentException("A model card has no field " + f + ".");
            }
        });
        String model = text(n, "model"), kind = text(n, "kind");
        if (!NAME.matcher(model).matches()) {
            throw new IllegalArgumentException("A model's name is letters, digits, '.', '_' and '-'.");
        }
        for (String t : TEXTS) {
            if (text(n, t).length() > MAX_TEXT) {
                throw new IllegalArgumentException("The field " + t + " is at most " + MAX_TEXT + " characters.");
            }
        }
        String risk = text(n, "riskTier");
        if (!Set.of("LOW", "MEDIUM", "HIGH").contains(risk)) {
            throw new IllegalArgumentException("The risk tier is LOW, MEDIUM or HIGH.");
        }
        JsonNode entry = n.get("lockEntry");
        if (entry == null || !entry.isObject()) {
            throw new IllegalArgumentException("A model card carries its models.lock entry as lockEntry.");
        }
        String sha;
        if (kind.equals("EXTRACT_T1")) {
            sha = text(entry, "sha256");
            text(entry, "version");
            if (!HEX64.matcher(sha).matches()) {
                throw new IllegalArgumentException("A rule pack's lockEntry gives its sha256 as 64 lower-case hex digits.");
            }
        } else {
            ModelsLock.Role role = switch (kind) {
                case "EXTRACT_T2" -> ModelsLock.Role.TIER2;
                case "EMBED" -> ModelsLock.Role.EMBED;
                case "LLM" -> ModelsLock.Role.LLM;
                default -> throw new IllegalArgumentException("A card's kind is EXTRACT_T1, EXTRACT_T2, EMBED or LLM.");
            };
            ObjectNode lock = JSON.createObjectNode().put("lock_version", 2);
            lock.putObject("models").set(model, entry);
            ModelsLock.Entry read = ModelsLock.parse(lock.toString().getBytes(StandardCharsets.UTF_8)).entry(model).orElseThrow();
            if (read.role() != role) {
                throw new IllegalArgumentException("A card of kind " + kind + " needs a lock entry of role " + role.key() + ".");
            }
            sha = read.modelSha256().orElse(null);
            if (sha == null && !read.hosted()) {
                throw new IllegalArgumentException("The lock entry names no model.onnx and no single GGUF file.");
            }
        }
        String lockJson = Hashes.canonical(entry);
        return new CardDocument(model, kind, lockJson, Hashes.sha256(lockJson), sha, text(n, "intendedUse"), text(n, "outOfScopeUse"),
                text(n, "limits"), text(n, "trainingData"), risk, text(n, "owner"), text(n, "monitoring"), text(n, "humanOversight"), languages(n, kind),
                usages(n, kind));
    }

    /**
     * The languages the model passed its exam in (S13): lower-case two-letter codes, each once, in the order given. An LLM card must list them,
     * since Tier 3 holds a passage in any language its card does not list; another kind may leave them out, meaning not limited.
     */
    private static List<String> languages(JsonNode n, String kind) {
        JsonNode v = n.get("languages");
        if (v == null || v.isNull()) {
            if (kind.equals("LLM")) {
                throw new IllegalArgumentException("An LLM card lists the languages its model passed its exam in, as languages.");
            }
            return null;
        }
        if (!v.isArray() || v.isEmpty() || v.size() > 64) {
            throw new IllegalArgumentException("The field languages is a list of one to 64 two-letter language codes.");
        }
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (JsonNode l : v) {
            if (!l.isTextual() || !LANGUAGE.matcher(l.textValue()).matches() || !out.add(l.textValue())) {
                throw new IllegalArgumentException("The field languages lists each language once, as a lower-case two-letter code such as en.");
            }
        }
        return List.copyOf(out);
    }

    /**
     * What an LLM card's model may be used for (S14): EXTRACT (Tier 3) and ANSWER (the Librarian), each once, in the order given. Absent means
     * EXTRACT only, as every card before S14 says; only an LLM card may list them.
     */
    private static List<String> usages(JsonNode n, String kind) {
        JsonNode v = n.get("usages");
        if (v == null || v.isNull()) {
            return null;
        }
        if (!kind.equals("LLM")) {
            throw new IllegalArgumentException("Only an LLM card lists usages.");
        }
        if (!v.isArray() || v.isEmpty() || v.size() > USAGES.size()) {
            throw new IllegalArgumentException("The field usages lists EXTRACT, ANSWER or both.");
        }
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (JsonNode u : v) {
            if (!u.isTextual() || !USAGES.contains(u.textValue()) || !out.add(u.textValue())) {
                throw new IllegalArgumentException("The field usages lists EXTRACT, ANSWER or both, each once.");
            }
        }
        return List.copyOf(out);
    }

    /** Whether the card's model may be used for {@code usage} (EXTRACT or ANSWER); a card with no usages is EXTRACT only. */
    public boolean usedFor(String usage) {
        return usages == null ? "EXTRACT".equals(usage) && kind.equals("LLM") : usages.contains(usage);
    }

    /** The canonical JSON of the whole card at {@code version}. */
    public String canonical(int version) {
        ObjectNode n = JSON.createObjectNode().put("model", model).put("version", version).put("kind", kind).put("intendedUse", intendedUse)
                .put("outOfScopeUse", outOfScopeUse).put("limits", limits).put("trainingData", trainingData).put("riskTier", riskTier)
                .put("owner", owner).put("monitoring", monitoring).put("humanOversight", humanOversight);
        try {
            n.set("lockEntry", JSON.readTree(lockEntryJson));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        if (languages != null) {                            // absent, not null, for a card of no language limit: its hash is as before S13
            languages.forEach(n.putArray("languages")::add);
        }
        if (usages != null) {                               // absent for a card that lists none: its hash is as before S14
            usages.forEach(n.putArray("usages")::add);
        }
        return Hashes.canonical(n);
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || !v.isTextual() || v.textValue().isBlank()) {
            throw new IllegalArgumentException("A model card needs the field " + field + ".");
        }
        return v.textValue();
    }
}
