// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

/**
 * The diff of two Editions of one Volume (S16 §1). The s16-diff lane implements {@code semantic-diff-1}:
 * <ul>
 * <li><b>Numbers</b> from both cards' facts, paired in order, each fact used once: the same whole (subject, concept, kind) naming one fact on
 * each side; the same table cell when the text diff aligned its passage; the same word offset in an aligned passage pair; the rest ADDED or
 * REMOVED. When several tiers state one fact, the tier S10's precedence prefers stands for it and the others are listed under it.</li>
 * <li><b>Triples</b>: a set difference over (subject, predicate, object) by value, blank nodes after canonical labelling within
 * {@link Caps#BLANK_NODE_STEPS}; a single-valued predicate ({@link Terms#singleValued}) with a new object is CHANGED.</li>
 * <li><b>Text</b> by chunk_sha256: the longest common subsequence of the two hash sequences aligns first, an equal hash outside it is MOVED,
 * unmatched runs pair at a shingle Jaccard of at least {@link Caps#PAIR_JACCARD} as CHANGED, the rest ADDED or REMOVED.</li>
 * </ul>
 * Deterministic: no model, no setting, no clock, no randomness; the same pair gives the same {@link DiffResult#diffSha256()} on every run and
 * every node, and the diff of (b, a) is the {@link DiffItem#mirror() mirror} of (a, b). An implementation keeps no shared mutable state, so
 * one instance serves every thread.
 */
public interface SemanticDiff {

    /** The algorithm's name ({@code edition_diffs.algo}). A change to what it gives is a new name, never a new version of this one. */
    String ALGO = "semantic-diff-1";

    /** The name of the algorithm this implementation is. */
    String algo();

    /**
     * The diff of side a (the earlier Edition: a stored diff always names it first, and the other order is its {@link DiffItem#mirror()
     * mirror}, made at read time) to side b. Answers {@link DiffResult#tooLarge()} past
     * {@link Caps#MAX_PASSAGES} passages on either side. Holds nothing of either side after it returns.
     */
    DiffResult diff(Side a, Side b, Terms terms);
}
