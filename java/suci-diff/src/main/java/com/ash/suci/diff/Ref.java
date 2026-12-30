// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.util.regex.Pattern;

/**
 * One side of a diff item: a reference into that side's Edition, never its text, value or label. The Edition is the side's (card a or card b),
 * so a reference names only what is inside it: a fact key, a quad's ids, or a passage's ordinal with its chunk_sha256. The schema holds each in
 * its own columns ({@code a_tier, a_ordinal, a_sha256, a_quad} and the same for b) and checks the shape against the section.
 */
public sealed interface Ref permits Ref.Fact, Ref.Quad, Ref.Passage {

    /** The section a reference of this shape belongs to. */
    Section section();

    /** A fact of the side's card: its key in {@code facts} is (card, tier, ordinal). */
    record Fact(int tier, int ordinal) implements Ref {
        public Fact {
            if (tier < 1 || tier > 3) {
                throw new IllegalArgumentException("A fact's tier is 1, 2 or 3.");
            }
            if (ordinal < 0) {
                throw new IllegalArgumentException("A fact's ordinal is not negative.");
            }
        }

        @Override
        public Section section() {
            return Section.NUMBERS;
        }
    }

    /** A statement of the side: its graph ({@code rdf_graphs.graph_id}) and its subject, predicate and object ({@code rdf_terms.term_id}). */
    record Quad(long graph, long subject, long predicate, long object) implements Ref {
        @Override
        public Section section() {
            return Section.TRIPLES;
        }
    }

    /** A passage of the side's card: its ordinal in {@code catalog_chunks} and the SHA-256 of its text. */
    record Passage(int ordinal, String chunkSha256) implements Ref {
        static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

        public Passage {
            if (ordinal < 0) {
                throw new IllegalArgumentException("A passage's ordinal is not negative.");
            }
            if (chunkSha256 == null || !SHA256.matcher(chunkSha256).matches()) {
                throw new IllegalArgumentException("A passage is named by the SHA-256 of its text, 64 lower-case hex digits.");
            }
        }

        @Override
        public Section section() {
            return Section.TEXT;
        }
    }
}
