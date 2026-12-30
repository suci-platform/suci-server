// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.disposition;

import com.ash.suci.records.Seats;
import java.time.LocalDate;
import java.util.UUID;

/** One due Edition and what was decided about it. {@code seats}: decided, approved, destroyed by. */
public record DispositionItem(UUID id, UUID cardId, UUID scheduleId, int scheduleVersion, LocalDate dueOn, DispositionState state, Decision decision,
        LocalDate keepUntil, Seats seats, UUID certificateId) {
}
