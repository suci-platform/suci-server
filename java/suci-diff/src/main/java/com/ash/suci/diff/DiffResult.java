// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * What {@link SemanticDiff} gives for a pair: DONE with its items in order (numbers, triples, text), their counts and the diff's SHA-256, or
 * TOO_LARGE with nothing. References only.
 *
 * @param coarse           a cap was reached ({@link Caps}): passage-level text, or blank-node parts reported as replaced
 * @param ontologiesDiffer the two sides were validated against different ontology versions
 * @param diffSha256       the SHA-256 of the items' canonical encoding: the same pair gives the same hash on every run and node
 */
public record DiffResult(DiffState state, boolean coarse, boolean ontologiesDiffer, String diffSha256, Counts counts, List<DiffItem> items) {

    static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    public DiffResult {
        Objects.requireNonNull(state, "state");
        items = List.copyOf(items);
        switch (state) {
            case DONE -> {
                if (diffSha256 == null || !SHA256.matcher(diffSha256).matches() || counts == null) {
                    throw new IllegalArgumentException("A finished diff has its SHA-256 and its counts.");
                }
            }
            case TOO_LARGE -> {
                if (diffSha256 != null || counts != null || !items.isEmpty() || coarse || ontologiesDiffer) {
                    throw new IllegalArgumentException("A diff too large to make has no items, hash or counts.");
                }
            }
            default -> throw new IllegalArgumentException("The algorithm answers DONE or TOO_LARGE.");
        }
    }

    /** The answer for a pair over {@link Caps#MAX_PASSAGES} passages an Edition. */
    public static DiffResult tooLarge() {
        return new DiffResult(DiffState.TOO_LARGE, false, false, null, null, List.of());
    }
}
