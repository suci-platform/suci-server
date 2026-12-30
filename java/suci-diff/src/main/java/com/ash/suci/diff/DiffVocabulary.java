// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

/**
 * The names the diff shares with the schema, the API and the jobs (S16 §0, §2), in one place so every lane spells them the same way.
 */
public final class DiffVocabulary {

    /** The permission that reads a diff: every role that reads, the agent role too (cut by its intersection). */
    public static final String COMPARE = "edition.compare";

    /** The audit action for a diff read: both card ids, the algorithm and diff_sha256 in its detail, never text; ALLOWED, DENIED or FAILED. */
    public static final String AUDIT = "edition.diff";

    /** The {@code work_queue} kind that makes a pair: (previous, new) at publish, or a pair asked for that took longer than {@link Caps#ANSWER_WITHIN}. */
    public static final String WORK = "diff.compute";

    private DiffVocabulary() {
    }
}
