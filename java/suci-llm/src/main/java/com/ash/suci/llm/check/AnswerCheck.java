// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.check;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/**
 * The Librarian's grounding rule (S14 §1, "Output and grounding"; Fable owns it), applied to every sentence of the model's answer after
 * {@link OutputCheck#document} has read it against the schema {@code {sentences: [{text, cites: [{p, quote}]}], unanswerable}}:
 *
 * <ul>
 * <li>a sentence is kept only if it has at least one cite, every cite's {@code p} is the number of a passage in this prompt (1 to n), and
 * every cite's {@code quote}, of 20 to 300 characters, is found verbatim in passage {@code p} (as the model was given it): exact characters,
 * no case folding, no trimming, no repair;</li>
 * <li>a sentence that fails is dropped whole, never repaired, and counted;</li>
 * <li>no sentence left, or {@code unanswerable} true: there is no answer (the pipeline gives its fixed refusal, NO_SUPPORT).</li>
 * </ul>
 *
 * This proves a quote is in its passage; it does not prove the sentence follows from it (claim-level grounding is S19, stated in LIMITS).
 * Pure and stateless.
 */
public final class AnswerCheck {

    /** The bounds of a quote, in characters (code points). */
    public static final int MIN_QUOTE = 20, MAX_QUOTE = 300;
    /** A quote of spaces, dots or table rules is verbatim and grounds nothing (Fable L9): it needs this many letters or digits. */
    public static final int MIN_WORDISH = 12;

    /** One verified cite: passage {@code p} (from 1), the quote, and its offsets in that passage's text (the first occurrence). */
    public record Cite(int p, String quote, int start, int end) {
    }

    /** A kept sentence. */
    public record Sentence(String text, List<Cite> cites) {
        public Sentence {
            cites = List.copyOf(cites);
        }
    }

    /**
     * What the rule kept. {@code answered}: at least one sentence kept and the model did not say it cannot answer. {@code dropped}: the
     * sentences removed.
     */
    public record Checked(List<Sentence> sentences, int dropped, boolean unanswerable) {
        public Checked {
            sentences = List.copyOf(sentences);
        }

        public boolean answered() {
            return !unanswerable && !sentences.isEmpty();
        }
    }

    private AnswerCheck() {
    }

    /**
     * Applies the rule to an answer already read against the schema ({@code root}) over the passages as the model was given them, in prompt
     * order ({@code passages.get(0)} is passage 1).
     */
    public static Checked check(JsonNode root, List<String> passages) {
        List<Sentence> kept = new ArrayList<>();
        int dropped = 0;
        boolean unanswerable = root.path("unanswerable").asBoolean(false);
        for (JsonNode s : root.path("sentences")) {
            Sentence ok = sentence(s, passages);
            if (ok == null) {
                dropped++;
            } else {
                kept.add(ok);
            }
        }
        return new Checked(kept, dropped, unanswerable);
    }

    private static Sentence sentence(JsonNode s, List<String> passages) {
        JsonNode text = s.path("text"), cites = s.path("cites");
        if (!text.isTextual() || text.asText().isBlank() || !cites.isArray() || cites.isEmpty()) {
            return null;
        }
        List<Cite> out = new ArrayList<>();
        for (JsonNode c : cites) {
            JsonNode p = c.path("p"), q = c.path("quote");
            if (!p.canConvertToInt() || !p.isIntegralNumber() || !q.isTextual()) {
                return null;
            }
            int n = p.asInt();
            String quote = q.asText();
            int chars = quote.codePointCount(0, quote.length());
            if (n < 1 || n > passages.size() || chars < MIN_QUOTE || chars > MAX_QUOTE || wordish(quote) < MIN_WORDISH) {
                return null;
            }
            int at = passages.get(n - 1).indexOf(quote);
            if (at < 0) {
                return null;
            }
            out.add(new Cite(n, quote, at, at + quote.length()));
        }
        return new Sentence(text.asText(), out);
    }

    /** The letters and digits of a quote, in code points, in any script. */
    static int wordish(String quote) {
        return (int) quote.codePoints().filter(Character::isLetterOrDigit).count();
    }
}
