// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import com.ash.suci.records.Seats;
import java.util.List;
import java.util.UUID;

/** An erasure: its basis, state, the Editions it names and its seats (proposed, approved by; each Edition's destroyer is the third). */
public record ErasureRequest(UUID id, ErasureBasis basis, UUID caseId, ErasureState state, List<UUID> cards, Seats seats) {
    public ErasureRequest {
        cards = List.copyOf(cards);
    }
}
