// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.disposition;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Deciding and carrying out a disposition. Three different people (decide, approve, destroy; {@link com.ash.suci.records.Seats}); the hold is
 * judged last, in the destroying transaction; the newest Edition of a live Volume is destroyed only with the Volume withdrawn in the same
 * change. A failure leaves the item FAILED and the key whole or gone, never half.
 */
public interface Disposition {

    /** disposition.decide proposes DESTROY, or KEEP until {@code keepUntil}, with one sealed sentence. */
    void decide(UUID item, Decision decision, LocalDate keepUntil, String sentence, String actor);

    /** The id of the proposed disposition.approve change, whose reason is {@link DispositionChanges#REASON}. */
    UUID proposeApproval(UUID item, String actor);

    /** keys.manage carries out an approved item (key.shred and the certificate, one transaction); the certificate's id. */
    UUID destroy(UUID item, String actor);

    List<DispositionItem> items(DispositionState state, String actor);
}
