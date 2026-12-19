// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.dock;

import com.ash.suci.app.editions.EditionService;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgEditions;
import java.util.Optional;
import java.util.UUID;

/**
 * One step of the Dock's saga, in its own file (Sprint 10): a lane adds a step as a Spring bean implementing this, named as the saga names
 * it, and {@link DockService} dispatches to it without anyone editing the Dock. The saga's order and the steps' names stay the Dock's
 * ({@link DockService#QUEUED}); a step the saga names that no bean provides runs its built-in stub, which records that it was skipped.
 *
 * <p>A step runs on any node and may run twice (a claim that ran out): it must end with exactly one of {@link Context#finish} or
 * {@link Context#skipped}, whose transaction records the step once and queues the next one. It throws {@link Context#permanent} when the
 * Edition can never pass it (the acquisition fails at once), and anything else to be retried later.
 */
public interface DockStep {

    /** The step's name in the saga ({@code saga_steps.step}), e.g. {@code facts}. */
    String name();

    /** Whether the step needs the Dock's gate (the SHACL gate and graph writer) wired before it runs. */
    default boolean needsGate() {
        return false;
    }

    /** Does the step for one claimed piece of work. Returns what {@link Context#finish} returned. */
    boolean run(Context ctx);

    /** What a step sees of its work, and the two ways it ends. */
    interface Context {
        PgDock.Work work();

        UUID acquisition();

        /** The Edition (signed, committed, not yet published). */
        PgEditions.Card card();

        String acquiredBy();

        String nodeId();

        /** The Dock's gate (null for a step that does not need it). */
        Gate gate();

        /** The Edition's content, checked again (signature, hash, key); a failed check is permanent. */
        EditionService.Opened open();

        /** An earlier step's recorded detail (JSON), if it is done. */
        Optional<String> detail(String step);

        /**
         * Records the step with {@code detailJson} and writes {@code results}, in one transaction that also queues the next step; refused
         * (permanent) when the Edition was shredded meanwhile, since a step must never write plaintext after a shred. Returns false when
         * the step had been done already (its results are not written again).
         */
        boolean finish(String detailJson, PgDock.Results results);

        /** Records that the step had nothing to do, and why, and queues the next step. */
        boolean skipped(String why);

        /** An exception that fails the acquisition at once with {@code message} (one sentence). */
        RuntimeException permanent(String message);
    }
}
