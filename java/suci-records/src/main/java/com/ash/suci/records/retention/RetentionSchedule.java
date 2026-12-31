// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.retention;

import java.time.Period;
import java.util.UUID;

/**
 * A schedule at one version: its code, period (ISO 8601), trigger, action and the citation it rests on, bound to an ontology record class
 * ({@code recordClassIri}, null when it is bound to nodes only).
 */
public record RetentionSchedule(UUID id, int version, String code, String recordClassIri, Period period, RetentionTrigger trigger, String eventConcept,
        RetentionAction action, String citation) {
}
