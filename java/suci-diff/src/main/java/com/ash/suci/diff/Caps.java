// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.time.Duration;

/**
 * The fixed bounds of {@code semantic-diff-1} (S16 §1). They are part of the algorithm, not settings: a diff has no setting that changes its
 * result, so the same pair gives the same diff_sha256 on every node. Changing one is a new algorithm name.
 */
public final class Caps {

    /** Passages an Edition up to which the text is compared with word marks; past it the diff is passage-level only and coarse. */
    public static final int FINE_PASSAGES = 20_000;

    /** Changed passage pairs given word-level marks (Myers); past it the rest are shown whole and the diff is coarse. */
    public static final int WORD_MARKED_PAIRS = 2_000;

    /** Passages an Edition past which the diff is TOO_LARGE: no items, one sentence. */
    public static final int MAX_PASSAGES = 100_000;

    /** Canonical labelling steps (RDFC-1.0) a graph; past it the blank-node parts are reported as replaced and the diff is coarse. */
    public static final int BLANK_NODE_STEPS = 100_000;

    /** Unmatched passages pair old to new when the Jaccard overlap of their word shingles of this many words is at least {@link #PAIR_JACCARD}. */
    public static final int SHINGLE_WORDS = 3;

    /** See {@link #SHINGLE_WORDS}. */
    public static final double PAIR_JACCARD = 0.5;

    /** A pair asked for that is not stored yet is answered if it is worked out within this; otherwise 202 and a job (S16 §1). */
    public static final Duration ANSWER_WITHIN = Duration.ofSeconds(10);

    private Caps() {
    }
}
