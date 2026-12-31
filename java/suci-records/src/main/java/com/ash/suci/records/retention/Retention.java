// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.retention;

import com.ash.suci.core.CallNumber;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Schedules, bindings and events (retention.manage). Setting a schedule and binding one are maker-checker (retention.schedule.set,
 * retention.bind). An Edition's schedule is its record class's if the ontology gives it one, else the nearest binding up the tree, else none:
 * with none, nothing is ever due.
 */
public interface Retention {

    /** The id of the proposed retention.schedule.set change (a new schedule, or a new version of one). */
    UUID proposeSchedule(RetentionSchedule schedule, String reason, String actor);

    /** The id of the proposed retention.bind change. */
    UUID proposeBinding(CallNumber node, UUID schedule, String reason, String actor);

    UUID recordEvent(CallNumber volume, String eventConcept, LocalDate occurredOn, String actor);

    List<RetentionSchedule> schedules(String actor);

    /** The schedule that rules an Edition now, with its version, or empty. */
    Optional<RetentionSchedule> scheduleOf(UUID card);

    /** The day an Edition falls due under a schedule, or empty while its trigger has not happened (no supersession, no event yet). */
    Optional<LocalDate> dueOn(UUID card, RetentionSchedule schedule);
}
