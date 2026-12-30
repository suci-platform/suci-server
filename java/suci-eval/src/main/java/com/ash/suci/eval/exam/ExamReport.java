// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

import com.ash.suci.llm.Hashes;
import com.ash.suci.trust.sign.SigningKey;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A Library Exam report: the canonical JSON of the runner's body (keys sorted at every level), its markdown, and the signature over the
 * canonical bytes made with the Edition signer (ML-DSA-65 and Ed25519, purpose {@value #PURPOSE}), so anyone holding the node's published
 * keys can check that the report is the one the exam wrote.
 */
public record ExamReport(String canonical, String sha256, String markdown) {

    public static final String PURPOSE = "suci-library-exam/1";

    /** A signature and the key that made it. */
    public record Signed(byte[] signature, String keyId) {
        public String base64() {
            return Base64.getEncoder().encodeToString(signature);
        }
    }

    public static ExamReport of(Map<String, Object> body) {
        String canonical = Hashes.canonical(body);
        return new ExamReport(canonical, Hashes.sha256(canonical), markdown(body));
    }

    public byte[] bytes() {
        return canonical.getBytes(StandardCharsets.UTF_8);
    }

    public Signed sign(SigningKey key) {
        return new Signed(key.sign(PURPOSE, bytes()), key.keyId());
    }

    public static boolean verify(SigningKey.PublicKeys keys, String canonical, byte[] signature) {
        return SigningKey.verify(keys, PURPOSE, canonical.getBytes(StandardCharsets.UTF_8), signature);
    }

    /** The detached signature file the CLI writes beside the report. */
    public static Map<String, Object> signatureFile(ExamReport r, Signed s, SigningKey.PublicKeys keys) {
        Map<String, Object> m = new TreeMap<>();
        m.put("purpose", PURPOSE);
        m.put("algorithms", SigningKey.ALGORITHMS);
        m.put("reportSha256", r.sha256());
        m.put("keyId", s.keyId());
        m.put("signature", s.base64());
        m.put("mlDsaPublic", Base64.getEncoder().encodeToString(keys.mlDsa()));
        m.put("ed25519Public", Base64.getEncoder().encodeToString(keys.ed25519()));
        return m;
    }

    @SuppressWarnings("unchecked")
    static String markdown(Map<String, Object> b) {
        Map<String, Object> exam = (Map<String, Object>) b.get("exam");
        StringBuilder s = new StringBuilder("# Library Exam report: ").append(exam.get("id")).append(" v").append(exam.get("version")).append("\n\n");
        s.append("**Verdict: ").append(b.get("verdict")).append("**\n\n");
        s.append("- Kind: ").append(exam.get("kind")).append('\n');
        s.append("- Exam SHA-256: `").append(exam.get("sha256")).append("`\n");
        Map<String, Object> corpus = (Map<String, Object>) b.get("corpus");
        s.append("- Corpus SHA-256: `").append(corpus.get("sha256")).append("` (").append(corpus.get("files")).append(" files)\n");
        if (b.get("modelCard") instanceof Map<?, ?> card) {
            s.append("- Model card: ").append(card.get("id")).append(" (SHA-256 `").append(card.get("sha256")).append("`)\n");
        }
        s.append("- Subject: ").append(b.get("subject")).append('\n');
        if (b.get("runId") != null) {
            s.append("- Run: ").append(b.get("runId")).append('\n');
        }
        s.append("\n## Thresholds\n\n| Metric | Bound | Value | Met |\n|---|---|---|---|\n");
        for (Map<String, Object> t : (List<Map<String, Object>>) b.get("thresholds")) {
            s.append("| ").append(t.get("metric")).append(" | ").append(t.containsKey("min") ? ">= " + t.get("min") : "<= " + t.get("max")).append(" | ")
                    .append(t.get("value")).append(" | ").append(Boolean.TRUE.equals(t.get("met")) ? "yes" : "**no**").append(" |\n");
        }
        s.append("\n## Scores\n\n");
        ((Map<String, Object>) b.get("scores")).forEach((k, v) -> s.append("- ").append(k).append(": ").append(v).append('\n'));
        if (b.get("languages") instanceof Map<?, ?> langs) {
            s.append("\n## Per language\n\n| Language | Passages | Quantities | Recall | Relation F1 | Grounding rejects | Invalid | Unanswered |\n"
                    + "|---|---|---|---|---|---|---|---|\n");
            langs.forEach((l, v) -> {
                Map<String, Object> m = (Map<String, Object>) v;
                s.append("| ").append(l).append(" | ").append(m.get("passages")).append(" | ").append(m.get("quantities")).append(" | ").append(m.get("recall"))
                        .append(" | ").append(m.get("relationF1")).append(" | ").append(m.get("groundingRejects")).append(" | ").append(m.get("invalidAnswers"))
                        .append(" | ").append(m.get("unanswered")).append(" |\n");
            });
        }
        if (b.get("librarian") instanceof Map<?, ?> langs) {
            s.append("\n## The Librarian, per language\n\n| Language | Questions | Grounded sentences | Unanswerable refused | Citation precision "
                    + "| Answered | Invalid | Unanswered |\n|---|---|---|---|---|---|---|---|\n");
            langs.forEach((l, v) -> {
                Map<String, Object> m = (Map<String, Object>) v;
                s.append("| ").append(l).append(" | ").append(m.get("questions")).append(" | ").append(m.get("groundedSentenceRate")).append(" | ")
                        .append(m.get("noSupport")).append(" | ").append(m.get("citationPrecision")).append(" | ").append(m.get("answered")).append(" | ")
                        .append(m.get("invalidAnswers")).append(" | ").append(m.get("unansweredCalls")).append(" |\n");
            });
        }
        if (b.get("determinism") instanceof Map<?, ?> d) {
            s.append("\n## Determinism\n\n");
            if (d.get("nonDeterministic") != null) {
                s.append(d.get("nonDeterministic")).append('\n');
            } else {
                s.append(Boolean.TRUE.equals(d.get("identical")) ? "Bit-identical" : "**Not bit-identical**").append(" across runs and worker counts:\n\n");
                for (Map<String, Object> r : (List<Map<String, Object>>) d.get("runs")) {
                    s.append("- ").append(r.get("workers")).append(" worker(s): `").append(r.get("outputSha256")).append("`\n");
                }
            }
        }
        if (b.get("leakage") instanceof Map<?, ?> l) {
            List<?> hit = (List<?>) l.get("answeredForBlindReader");
            s.append("\n## Leakage\n\n").append(l.get("questions")).append(" questions asked by a reader who must see nothing: ")
                    .append(hit.isEmpty() ? "none answered.\n" : "answered for " + hit + ".\n");
        }
        List<?> failures = (List<?>) b.get("failures");
        if (!failures.isEmpty()) {
            s.append("\n## Why it failed\n\n");
            failures.forEach(f -> s.append("- ").append(f).append('\n'));
        }
        return s.toString();
    }
}
