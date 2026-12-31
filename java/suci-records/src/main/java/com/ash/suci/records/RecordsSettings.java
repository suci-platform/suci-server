// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.function.Function;

/**
 * The S17 settings ({@code suci.walls.*}, {@code suci.break-glass.*}, {@code suci.dsar.*}, {@code suci.retention.*}), checked at start: a
 * value out of range stops the start with one sentence. The schema holds the hard ceilings too (a crossing at most 90 days, break-glass at most
 * 24 hours).
 *
 * @param crossingMaxDays the longest crossing of a wall (owner decision 3: 30 by default, never over 90)
 * @param breakGlassHours how long an approved break-glass read lasts (owner decision 4: 4 by default, at most 24)
 * @param emergency       the emergency mode of break-glass (opens at once, reviewed afterwards): built and off until the owner decides
 * @param dsarCaseDays    how long an approved DSAR case stays open (30 by default)
 * @param sweepMinutes    how often the retention sweep runs
 * @param zone            the bank's stated time zone: due dates are days there
 */
public record RecordsSettings(int crossingMaxDays, int breakGlassHours, boolean emergency, int dsarCaseDays, int sweepMinutes, ZoneId zone) {

    public static final int CROSSING_CEILING_DAYS = 90;
    public static final int BREAK_GLASS_CEILING_HOURS = 24;

    /** The contract's defaults: emergency off. */
    public static final RecordsSettings DEFAULT = new RecordsSettings(30, 4, false, 30, 60, ZoneId.of("UTC"));

    public RecordsSettings {
        range("suci.walls.crossing-max-days", crossingMaxDays, 1, CROSSING_CEILING_DAYS);
        range("suci.break-glass.hours", breakGlassHours, 1, BREAK_GLASS_CEILING_HOURS);
        range("suci.dsar.case-days", dsarCaseDays, 1, 90);
        range("suci.retention.sweep-minutes", sweepMinutes, 1, 1440);
        if (zone == null) {
            throw new IllegalStateException("suci.retention.zone must name a time zone.");
        }
    }

    /** Reads the settings from {@code get} (a property, or null when unset). */
    public static RecordsSettings from(Function<String, String> get) {
        String zone = value(get, "suci.retention.zone", DEFAULT.zone().getId());
        ZoneId z;
        try {
            z = ZoneId.of(zone);
        } catch (DateTimeException e) {
            throw new IllegalStateException("suci.retention.zone must name a time zone: " + zone + ".");
        }
        String emergency = value(get, "suci.break-glass.emergency", "false");
        if (!emergency.equals("true") && !emergency.equals("false")) {
            throw new IllegalStateException("suci.break-glass.emergency must be true or false: " + emergency + ".");
        }
        return new RecordsSettings(num(get, "suci.walls.crossing-max-days", DEFAULT.crossingMaxDays()),
                num(get, "suci.break-glass.hours", DEFAULT.breakGlassHours()), Boolean.parseBoolean(emergency),
                num(get, "suci.dsar.case-days", DEFAULT.dsarCaseDays()), num(get, "suci.retention.sweep-minutes", DEFAULT.sweepMinutes()), z);
    }

    public Duration crossingMax() {
        return Duration.ofDays(crossingMaxDays);
    }

    public Duration breakGlass() {
        return Duration.ofHours(breakGlassHours);
    }

    public Duration dsarCase() {
        return Duration.ofDays(dsarCaseDays);
    }

    public Duration sweep() {
        return Duration.ofMinutes(sweepMinutes);
    }

    private static String value(Function<String, String> get, String key, String dflt) {
        String v = get.apply(key);
        return v == null || v.isBlank() ? dflt : v.strip();
    }

    private static int num(Function<String, String> get, String key, int dflt) {
        String v = value(get, key, String.valueOf(dflt));
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalStateException(key + " must be a whole number: " + v + ".");
        }
    }

    private static void range(String key, int v, int lo, int hi) {
        if (v < lo || v > hi) {
            throw new IllegalStateException(key + " must be between " + lo + " and " + hi + ": " + v + ".");
        }
    }
}
