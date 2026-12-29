// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier3;

import com.ash.suci.app.dock.DockJob;
import com.ash.suci.app.models.ModelGate;
import com.ash.suci.app.models.ModelHeld;
import com.ash.suci.llm.LlmGateway.Status;
import com.ash.suci.persistence.PgEditions;

/**
 * The {@code extract3} work_queue kind: Tier 3 after publication, never holding it back. Queued only where the subtree's policy turns
 * Tier 3 on and asks for the queue ({@code queue_after_publish}); off by default. Run under the Dock's name, so the Edition's subtree pays.
 * A budget spent or a provider failing is tried again later by the Dock; a policy turned off since the Edition was queued ends the job with
 * nothing written.
 */
public final class Extract3Job implements DockJob {

    /** Who the after-publish queue asks as: the calls are charged to the subtree, not to a person. */
    public static final String PRINCIPAL = "suci-dock";

    /** A budget or a provider that may allow the job later: the Dock tries again with its growing pause. */
    static final class TryLater extends RuntimeException {
        private static final long serialVersionUID = 1L;

        TryLater(String message) {
            super(message);
        }
    }

    private final Tier3Runner runner;

    private final ModelGate gate;

    public Extract3Job(Tier3Runner runner, ModelGate gate) {
        this.runner = runner;
        this.gate = gate;
    }

    @Override
    public String kind() {
        return EXTRACT3;
    }

    @Override
    public boolean wanted(PgEditions.Card card) {
        return runner.queuedFor(card);
    }

    @Override
    public void run(Context ctx) {
        Tier3Runner.Outcome o = runner.run(ctx.card(), ctx.open(), PRINCIPAL);
        if (o.status() == Status.OVER_BUDGET || o.status() == Status.TIMEOUT || o.status() == Status.PROVIDER_ERROR) {
            throw new TryLater("Tier 3 for " + ctx.card().editionDn() + " waits: " + o.status()
                    + o.retryAt().map(t -> " until " + t).orElse("") + ".");
        }
        // a held model waits for its card; it is not the policy's refusal, which ends the job
        // so is a language hold (S13): shown on the Dock like a model hold, and run once the card lists the language
        if (o.status() == Status.POLICY && o.reason() != null && (o.reason().startsWith(ModelHeld.PREFIX) || o.reason().startsWith(Tier3Runner.LANGUAGE_HOLD))) {
            throw new ModelHeld(o.reason(), gate.retryAfter());
        }
        ctx.done(o.results() == null ? c -> {
        } : o.results());
    }
}
