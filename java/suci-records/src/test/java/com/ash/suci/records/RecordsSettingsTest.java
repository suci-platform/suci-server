// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.ZoneId;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The S17 settings: the contract's defaults (emergency off), the ceilings, one sentence for a bad value. */
class RecordsSettingsTest {

    @Test
    void theDefaultsAreTheContractsAndTheEmergencyModeIsOff() {
        RecordsSettings s = RecordsSettings.from(k -> null);
        assertEquals(RecordsSettings.DEFAULT, s);
        assertEquals(30, s.crossingMaxDays());
        assertEquals(4, s.breakGlassHours());
        assertFalse(s.emergency());
        assertEquals(ZoneId.of("UTC"), s.zone());
    }

    @Test
    void ceilingsHoldAndABadValueStopsTheStartInOneSentence() {
        assertThrows(IllegalStateException.class, () -> RecordsSettings.from(Map.of("suci.walls.crossing-max-days", "91")::get));
        assertThrows(IllegalStateException.class, () -> RecordsSettings.from(Map.of("suci.break-glass.hours", "25")::get));
        assertThrows(IllegalStateException.class, () -> RecordsSettings.from(Map.of("suci.break-glass.emergency", "yes")::get));
        var e = assertThrows(IllegalStateException.class, () -> RecordsSettings.from(Map.of("suci.retention.zone", "Mars/Olympus")::get));
        assertEquals(1, e.getMessage().split("\\. ").length, e.getMessage());
        assertEquals(90, RecordsSettings.from(Map.of("suci.walls.crossing-max-days", "90")::get).crossingMaxDays());
    }
}
