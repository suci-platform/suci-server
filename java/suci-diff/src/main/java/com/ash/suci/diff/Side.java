// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * One Edition as the diff reads it, in memory and for the length of one computation: its passages (with their text, for the word overlap and
 * the word marks), its facts (with their values, for pairing and CHANGED), and its statements. Nothing of it is stored: the diff keeps
 * references only. No {@code toString} here or in the nested records prints text, a value or a label, so a log line or an exception message
 * cannot carry one.
 *
 * @param card              the Edition's card
 * @param version           its number in the Volume
 * @param passages          by ordinal
 * @param facts             every tier's, by (tier, ordinal)
 * @param quads             the Edition graph's statements, and the Domain KG statements routed from it that the caller may show
 * @param ontologyVersions  the ontology version IRIs it was validated against, sorted: a difference is said in one line
 */
public record Side(UUID card, int version, List<Passage> passages, List<Fact> facts, List<Ref.Quad> quads, List<String> ontologyVersions) {

    public Side {
        Objects.requireNonNull(card, "card");
        passages = List.copyOf(passages);
        facts = List.copyOf(facts);
        quads = List.copyOf(quads);
        ontologyVersions = List.copyOf(ontologyVersions);
    }

    @Override
    public String toString() {
        return "Side[card=" + card + ", version=" + version + ", passages=" + passages.size() + ", facts=" + facts.size() + ", quads=" + quads.size() + "]";
    }

    /**
     * A passage.
     *
     * @param kind  TEXT or TABLE ({@code catalog_chunks.kind})
     * @param text  its text: read for the comparison, never kept
     * @param start where it starts in the Edition's text (the start of its {@code span_ref}): a fact's span is placed in it by this, so the
     *              number pairing can find the fact's word offset inside the passage
     */
    public record Passage(int ordinal, String chunkSha256, String kind, String text, int start) {
        public Passage {
            new Ref.Passage(ordinal, chunkSha256);                        // the same checks as the reference it becomes
            Objects.requireNonNull(text, "text");
            if (start < 0) {
                throw new IllegalArgumentException("A passage starts at a place in the text that is not negative.");
            }
        }

        /** A passage that starts at the beginning of the text (one-passage tests). */
        public Passage(int ordinal, String chunkSha256, String kind, String text) {
            this(ordinal, chunkSha256, kind, text, 0);
        }

        /** This passage as a diff reference. */
        public Ref.Passage ref() {
            return new Ref.Passage(ordinal, chunkSha256);
        }

        @Override
        public String toString() {
            return "Passage[" + ordinal + ", " + chunkSha256 + "]";
        }
    }

    /**
     * A fact, as {@code facts} holds it. The pairing key is (subjectIri, conceptIri, kind); CHANGED is any difference in op, value, valueHi,
     * valueDate, unitUcum, currency or asOf; a difference and a percentage are given only when unit and currency are equal (no conversion).
     *
     * @param passage   the ordinal of the passage its span lies in, or null when it lies in none
     * @param extractor the Tier 1 version, the Tier 2 fingerprint or the Tier 3 call that produced it
     */
    public record Fact(int tier, int ordinal, String kind, String subjectIri, String conceptIri, String op, BigDecimal value, BigDecimal valueHi,
            LocalDate valueDate, String unitUcum, String currency, LocalDate asOf, String tableRef, String spanRef, Integer passage, String extractor) {
        public Fact {
            new Ref.Fact(tier, ordinal);
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(extractor, "extractor");
        }

        /** This fact as a diff reference. */
        public Ref.Fact ref() {
            return new Ref.Fact(tier, ordinal);
        }

        @Override
        public String toString() {
            return "Fact[" + tier + "/" + ordinal + "]";
        }
    }
}
