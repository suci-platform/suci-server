// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.retention;

import java.time.Instant;
import java.time.LocalDate;
import java.time.Period;
import java.time.ZoneId;
import java.util.Optional;

/**
 * When an Edition falls due (S17 §4): the trigger's day in the bank's time zone plus the schedule's period. PUBLISHED counts from the day it
 * was first published (or released from the Hold Shelf); SUPERSEDED from the day a later Edition of its Volume was first published; EVENT
 * from the day of the latest recorded event of the schedule's concept for its Volume. A trigger that has not happened yet gives no day:
 * nothing is due. A KEEP moves the day to its keep-until day. Pure: no clock, no store.
 */
public final class DueDates {

    private DueDates() {
    }

    /**
     * @param published  when the Edition was first readable (null: never published, never due)
     * @param superseded when a later Edition of its Volume was first readable, or null
     * @param event      the day of the latest event of the schedule's concept for its Volume, or null
     */
    public static Optional<LocalDate> due(RetentionTrigger trigger, Period period, ZoneId zone, Instant published, Instant superseded, LocalDate event) {
        if (published == null) {
            return Optional.empty();
        }
        LocalDate from = switch (trigger) {
            case PUBLISHED -> day(published, zone);
            case SUPERSEDED -> superseded == null ? null : day(superseded, zone);
            case EVENT -> event;
        };
        return from == null ? Optional.empty() : Optional.of(from.plus(period));
    }

    /** Whether an Edition due on {@code due} is due on {@code today}: on the day, never the day before. */
    public static boolean isDue(LocalDate due, LocalDate today) {
        return !today.isBefore(due);
    }

    /** The day an instant falls on in the bank's time zone. */
    public static LocalDate day(Instant t, ZoneId zone) {
        return t.atZone(zone).toLocalDate();
    }

    /** A schedule's period as the schema keeps it: years, months, weeks and days, at least one, none negative. */
    public static Period period(String iso) {
        String s = iso == null ? "" : iso.strip();
        if (!s.matches("^P([0-9]+Y)?([0-9]+M)?([0-9]+W)?([0-9]+D)?$") || s.equals("P")) {
            throw new IllegalArgumentException("A retention period is an ISO 8601 period of years, months, weeks or days, such as P7Y.");
        }
        Period p;
        try {
            p = Period.parse(s);
        } catch (java.time.DateTimeException e) {
            throw new IllegalArgumentException("A retention period is an ISO 8601 period of years, months, weeks or days, such as P7Y.");
        }
        if (p.isZero()) {
            throw new IllegalArgumentException("A retention period is longer than nothing.");
        }
        return p;
    }
}
