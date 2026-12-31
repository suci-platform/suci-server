// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import com.ash.suci.records.ReviewOutcome;
import java.time.Instant;
import java.util.UUID;

/**
 * A crossing (owner decision 3): one wall lifted for one person until {@code expiresAt} (the reason stays sealed and is not part of this view).
 * Live only while now is inside its window and it was not ended early; it grants nothing by itself.
 */
public record Crossing(UUID id, UUID wallId, String principalId, Instant validFrom, Instant expiresAt, UUID changeId, Instant endedAt, String endedBy,
        String reviewedBy, Instant reviewedAt, ReviewOutcome outcome) {

    /** Whether it lifts its wall at {@code t}. */
    public boolean liveAt(Instant t) {
        return !t.isBefore(validFrom) && t.isBefore(expiresAt) && (endedAt == null || t.isBefore(endedAt));
    }

    /** When it stops counting: its end or its early end. */
    public Instant ends() {
        return endedAt != null && endedAt.isBefore(expiresAt) ? endedAt : expiresAt;
    }
}
