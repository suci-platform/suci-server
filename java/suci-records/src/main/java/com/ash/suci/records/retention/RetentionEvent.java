// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.retention;

import com.ash.suci.core.CallNumber;
import java.time.LocalDate;
import java.util.UUID;

/** Something that happened to a Volume on a day (the bank's time zone), which an EVENT schedule counts from. */
public record RetentionEvent(UUID id, CallNumber volume, String eventConcept, LocalDate occurredOn, String recordedBy) {
}
