// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

/**
 * The names the ripple shares with the schema, the API and the jobs (S16 §0, §3), in one place so every lane spells them the same way.
 */
public final class RippleVocabulary {

    /** Permissions: work and close tasks (writer, curator, with content.curate at the document); see runs whole (compliance-officer). */
    public static final String TASK_WORK = "task.work", OVERSEE = "ripple.oversee";

    /**
     * Audit actions, each ALLOWED, DENIED or FAILED: a run (its id, the card, counts of tasks by kind; never the withheld count), closing a
     * task, naming a Volume's owner.
     */
    public static final String AUDIT_RUN = "ripple.run", AUDIT_TASK_CLOSE = "task.close", AUDIT_OWNER_SET = "volume.owner.set";

    /** The {@code work_queue} kind of a run for one published Edition. */
    public static final String WORK = "ripple.run";

    /** Counted edges a run makes tasks of; past it the run is truncated, which ripple.oversee sees and LIMITS states. */
    public static final int MAX_EDGES = 5_000;

    /** The stale-answer notice, the one sentence; the date is the answer's, as the asker's console shows dates. */
    public static final String NOTICE = "An answer you received on %s relied on a passage that has since changed.";

    private RippleVocabulary() {
    }
}
