// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.retention;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.LocalDate;
import java.time.Period;
import java.time.ZoneId;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Due dates (S17 §4): a day in the bank's zone, due on the day and never the day before; no trigger, never due. */
class DueDatesTest {

    static final ZoneId TORONTO = ZoneId.of("America/Toronto");
    static final Instant PUBLISHED = Instant.parse("2019-03-01T03:30:00Z");   // still 28 February in Toronto

    @Test
    void dueOnTheDayInTheBanksZoneNeverTheDayBefore() {
        LocalDate due = DueDates.due(RetentionTrigger.PUBLISHED, Period.ofYears(7), TORONTO, PUBLISHED, null, null).orElseThrow();
        assertEquals(LocalDate.of(2026, 2, 28), due, "the day it was published where the bank is");
        assertFalse(DueDates.isDue(due, due.minusDays(1)));
        assertTrue(DueDates.isDue(due, due));
        assertTrue(DueDates.isDue(due, due.plusDays(1)));
    }

    @Test
    void eachTriggerCountsFromItsOwnDay() {
        Instant later = Instant.parse("2021-06-15T12:00:00Z");
        assertEquals(Optional.empty(), DueDates.due(RetentionTrigger.SUPERSEDED, Period.ofYears(5), TORONTO, PUBLISHED, null, null), "not superseded yet");
        assertEquals(Optional.of(LocalDate.of(2026, 6, 15)), DueDates.due(RetentionTrigger.SUPERSEDED, Period.ofYears(5), TORONTO, PUBLISHED, later, null));
        assertEquals(Optional.empty(), DueDates.due(RetentionTrigger.EVENT, Period.ofYears(5), TORONTO, PUBLISHED, later, null), "no event yet");
        assertEquals(Optional.of(LocalDate.of(2030, 1, 31)), DueDates.due(RetentionTrigger.EVENT, Period.ofMonths(1), TORONTO, PUBLISHED, null,
                LocalDate.of(2029, 12, 31)));
        assertEquals(Optional.empty(), DueDates.due(RetentionTrigger.PUBLISHED, Period.ofYears(1), TORONTO, null, null, null), "never published, never due");
    }

    @Test
    void aPeriodIsYearsMonthsWeeksOrDays() {
        assertEquals(Period.ofYears(7), DueDates.period("P7Y"));
        assertEquals(Period.of(1, 2, 3 * 7 + 4), DueDates.period("P1Y2M3W4D"));
        for (String bad : new String[] {"P", "P0Y", "PT5H", "-P1Y", "7 years", "P99999999999999999999Y", null}) {
            assertThrows(IllegalArgumentException.class, () -> DueDates.period(bad), String.valueOf(bad));
        }
    }
}
