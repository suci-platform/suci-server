// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import com.ash.suci.core.CallNumber;
import com.ash.suci.records.ReviewOutcome;
import java.time.Instant;
import java.util.UUID;

/** A break-glass grant: READ at one node for a time (at most 24 hours). The reason stays sealed and is not part of this view. */
public record BreakGlassGrant(UUID id, String principalId, CallNumber node, BreakGlassMode mode, Instant openedAt, Instant expiresAt, Instant closedAt,
        String closedBy, UUID changeId, String reviewedBy, Instant reviewedAt, ReviewOutcome outcome) {

    /** Whether it opens its node at {@code t}. */
    public boolean liveAt(Instant t) {
        return !t.isBefore(openedAt) && t.isBefore(expiresAt) && (closedAt == null || t.isBefore(closedAt));
    }

    /** When it stops counting: its end or its early close. */
    public Instant ends() {
        return closedAt != null && closedAt.isBefore(expiresAt) ? closedAt : expiresAt;
    }
}
