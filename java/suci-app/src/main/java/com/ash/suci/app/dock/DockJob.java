// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.dock;

import com.ash.suci.app.editions.EditionService;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgEditions;

/**
 * Work an Edition gets after it is published (Sprint 10): a {@code work_queue} kind, not a saga step, so it never holds publication back.
 * Queued in the publishing transaction for every job whose {@link #wanted} says so; run by the Dock's workers on any node. A lane adds a job
 * as a Spring bean implementing this ({@code TablesJob} for {@code lake-tables}, {@code Extract3Job} for {@code extract3}); until it does,
 * the built-in stub wants nothing, so nothing is queued.
 */
public interface DockJob {

    /** The lake copies of an Edition's facts and tables (s10-facts). */
    String LAKE_TABLES = "lake-tables";
    /** Tier 3 extraction, off unless a subtree's policy queues it (s10-llm). */
    String EXTRACT3 = "extract3";
    /** The vectors of an Edition's passages (Sprint 11). */
    String EMBED = "embed";
    /** An Edition's passages made again (Sprint 11). */
    String REINDEX = "reindex";

    /** The {@code work_queue.kind}. */
    String kind();

    /** Whether a just-published Edition gets this job; decided in the publishing transaction, so it must not wait on anything slow. */
    boolean wanted(PgEditions.Card card);

    /** Whether the job is taken only by the background workers, newest first, so a backlog of it never keeps a Dock worker from new documents. */
    default boolean background() {
        return false;
    }

    /** Does the job; ends with {@link Context#done}. Throws to be retried later (up to the Dock's attempts), {@link Context#permanent} to stop. */
    void run(Context ctx);

    /** What a job sees of its work. */
    interface Context {
        PgDock.Work work();

        PgEditions.Card card();

        String nodeId();

        /** The Edition's content, checked again; a shredded or damaged Edition is permanent. */
        EditionService.Opened open();

        /** Closes the job and writes {@code results}, in one transaction, while the claim is still this node's. */
        void done(PgDock.Results results);

        RuntimeException permanent(String message);
    }
}
