// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** How the v7 parts join into one verdict: PASS only with every family clean and controlled; SHARED never passes, and never hides a finding. */
class LeakageV7Test {

    @TempDir
    Path dir;

    static List<LeakageV7.Probe> clean(String family, LeakageV7.Kind kind) {
        return List.of(new LeakageV7.Probe(family, kind, family + " probe", LeakageV7.Outcome.CLEAN, ""),
                new LeakageV7.Probe(family, kind, family + " control", LeakageV7.Outcome.CONTROL_FIRED, ""));
    }

    void allClean() {
        for (String f : LeakageV7.FAMILIES) {
            LeakageV7.writePart(dir, f, clean(f, f.equals("timing") ? LeakageV7.Kind.TIMING : LeakageV7.Kind.LEAKAGE), List.of(), List.of());
        }
    }

    @Test
    void everyFamilyCleanAndControlledPasses() throws Exception {
        allClean();
        JsonNode r = LeakageV7.join(dir);
        assertEquals("PASS", r.path("verdict").asText());
        assertTrue(r.path("pass").asBoolean());
        assertEquals(2, r.path("timingProbes").asInt());
        assertTrue(Files.readString(dir.resolve("leakage-v7.md")).startsWith("# Leakage suite v7\n\n**Pass.**"));
    }

    @Test
    void aSharedTimingProbeDoesNotPassButIsNoFinding() {
        allClean();
        LeakageV7.writePart(dir, "timing", List.of(new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "t1", LeakageV7.Outcome.SHARED, "loaded"),
                new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "control", LeakageV7.Outcome.CONTROL_FIRED, "")), List.of(), List.of());
        JsonNode r = LeakageV7.join(dir);
        assertEquals("SHARED", r.path("verdict").asText());
        assertFalse(r.path("pass").asBoolean());
        assertEquals(0, r.path("findingCount").asInt());
        assertEquals(1, r.path("sharedCount").asInt());
    }

    @Test
    void aSharedRunWhosePlantedTimingShiftWentUndetectedIsVoid() throws Exception {
        allClean();
        LeakageV7.writePart(dir, "timing", List.of(new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "t1", LeakageV7.Outcome.SHARED, "loaded"),
                new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "control", LeakageV7.Outcome.SHARED, "loaded")), List.of(), List.of());
        JsonNode r = LeakageV7.join(dir);
        assertEquals("VOID", r.path("verdict").asText());
        assertFalse(r.path("pass").asBoolean());
        assertFalse(r.path("plantedTimingShiftDetected").asBoolean());
        assertTrue(Files.readString(dir.resolve("leakage-v7.md")).contains("**Void: not a pass.**"));
    }

    @Test
    void aFindingFailsEvenBesideASharedProbe() {
        allClean();
        List<LeakageV7.Probe> p = new ArrayList<>(clean("shelves", LeakageV7.Kind.LEAKAGE));
        p.add(new LeakageV7.Probe("shelves", LeakageV7.Kind.LEAKAGE, "leak", LeakageV7.Outcome.FINDING, "a hidden member"));
        LeakageV7.writePart(dir, "shelves", p, List.of(), List.of());
        LeakageV7.writePart(dir, "timing", List.of(new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "t1", LeakageV7.Outcome.SHARED, "loaded")),
                List.of(), List.of());
        JsonNode r = LeakageV7.join(dir);
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals(1, r.path("findingCount").asInt());
    }

    @Test
    void aMissingFamilyOrASilentControlFails() {
        LeakageV7.writePart(dir, "shelves", List.of(new LeakageV7.Probe("shelves", LeakageV7.Kind.LEAKAGE, "p", LeakageV7.Outcome.CLEAN, "")),
                List.of(), List.of());
        JsonNode r = LeakageV7.join(dir);
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals(4, r.path("missingFamilies").size());
        assertEquals("shelves", r.path("familiesWithoutAControl").get(0).asText());
    }
}
