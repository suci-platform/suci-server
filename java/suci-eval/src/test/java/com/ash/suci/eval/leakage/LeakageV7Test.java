// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** How the v7 parts join into one verdict: PASS only with every family clean and controlled; SHARED never passes, and never hides a finding. */
class LeakageV7Test {

    @TempDir
    Path dir;

    static List<LeakageV7.Probe> clean(String family, LeakageV7.Kind kind) {
        return List.of(new LeakageV7.Probe(family, kind, family + " probe", LeakageV7.Outcome.CLEAN, ""),
                new LeakageV7.Probe(family, kind, family + " control", LeakageV7.Outcome.CONTROL_FIRED, "", false, kind == LeakageV7.Kind.TIMING));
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
                new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "control", LeakageV7.Outcome.CONTROL_FIRED, "", false, true)), List.of(), List.of());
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

    // ---- the verdict file: what the scripts and the sprint gate read ------------------------------------------------------------------

    String verdictFile() throws Exception {
        return Files.readString(dir.resolve(LeakageV7.VERDICT), StandardCharsets.UTF_8);
    }

    /** A timing measurement whose figures say SHARED, as every undecided probe's do (and under the old key too, which nothing may read). */
    static List<LeakageV7.Residual> sharedMeasurement() {
        return List.of(new LeakageV7.Residual("timing", "t1 paired shift", "beside the gate",
                LeakageV7.figures("pairedShiftMillis", 0.9, "probeVerdict", "SHARED", "verdict", "SHARED")));
    }

    @ParameterizedTest(name = "parts {0}, failed {1}, shared {2}, planted shift {3}: {4}")
    @CsvSource({
            "false, false, false, false, NOTRUN",
            "false, true,  true,  true,  NOTRUN",
            "true,  false, false, false, PASS",
            "true,  false, false, true,  PASS",
            "true,  false, true,  true,  SHARED",
            "true,  false, true,  false, VOID",
            "true,  true,  false, false, FAIL",
            "true,  true,  false, true,  FAIL",
            "true,  true,  true,  true,  FAIL",
            "true,  true,  true,  false, FAIL"})
    void theVerdictOverEveryCombination(boolean anyPart, boolean failed, boolean shared, boolean planted, String want) {
        assertEquals(want, LeakageV7.verdict(anyPart, failed, shared, planted));
    }

    @Test
    void theVerdictFileHoldsTheRunsOneWord() throws Exception {
        allClean();
        LeakageV7.writePart(dir, "timing", clean("timing", LeakageV7.Kind.TIMING), List.of(), sharedMeasurement());
        assertEquals("PASS", LeakageV7.join(dir).path("verdict").asText());
        assertEquals("PASS\n", verdictFile(), "a probe's own SHARED figure does not make the run SHARED");
    }

    @Test
    void aFindingBesideASharedMeasurementIsAFailInTheVerdictFile() throws Exception {
        allClean();
        List<LeakageV7.Probe> p = new ArrayList<>(clean("shelves", LeakageV7.Kind.LEAKAGE));
        p.add(new LeakageV7.Probe("shelves", LeakageV7.Kind.LEAKAGE, "leak", LeakageV7.Outcome.FINDING, "a hidden member"));
        LeakageV7.writePart(dir, "shelves", p, List.of(), List.of());
        LeakageV7.writePart(dir, "timing", List.of(new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "t1", LeakageV7.Outcome.SHARED, "loaded"),
                new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "control", LeakageV7.Outcome.CONTROL_FIRED, "", false, true)), List.of(), sharedMeasurement());
        assertEquals("FAIL", LeakageV7.join(dir).path("verdict").asText());
        assertEquals("FAIL\n", verdictFile());
        assertTrue(Files.readString(dir.resolve(LeakageV7.RESULT)).contains("\"probeVerdict\" : \"SHARED\""), "the probe's figure is still recorded");
    }

    @Test
    void aVoidRunIsVoidInTheVerdictFileThoughItsProbesSayShared() throws Exception {
        allClean();
        LeakageV7.writePart(dir, "timing", List.of(new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "t1", LeakageV7.Outcome.SHARED, "loaded"),
                new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "control", LeakageV7.Outcome.SHARED, "loaded")), List.of(), sharedMeasurement());
        assertEquals("VOID", LeakageV7.join(dir).path("verdict").asText());
        assertEquals("VOID\n", verdictFile());
    }

    @Test
    void aSharedRunIsSharedInTheVerdictFile() throws Exception {
        allClean();
        LeakageV7.writePart(dir, "timing", List.of(new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "t1", LeakageV7.Outcome.SHARED, "loaded"),
                new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "control", LeakageV7.Outcome.CONTROL_FIRED, "", false, true)), List.of(), sharedMeasurement());
        assertEquals("SHARED", LeakageV7.join(dir).path("verdict").asText());
        assertEquals("SHARED\n", verdictFile());
    }

    // ---- S13 review items 3, 5, 6 (before the quiet run, S18 §4) ----------------------------------------------------------------------

    @Test
    void aSharedRunWhoseOnlyFiredControlIsTheFarPlantNotTwiceTheGateIsVoid() {
        allClean();
        LeakageV7.writePart(dir, "timing", List.of(new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "t1", LeakageV7.Outcome.SHARED, "loaded"),
                new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "far plant", LeakageV7.Outcome.CONTROL_FIRED, ""),
                new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "twice the gate", LeakageV7.Outcome.SHARED, "unseen", false, true)), List.of(), List.of());
        JsonNode r = LeakageV7.join(dir);
        assertEquals("VOID", r.path("verdict").asText(), "a shift far past the gate proves nothing about a 1 ms one");
        assertTrue(r.path("plantedLeakDetected").asBoolean());
        assertFalse(r.path("plantedTwiceGateShiftDetected").asBoolean());
    }

    @Test
    void oneSidedProbesAreCountedAndNamedForWhoeverClosesOnShared() throws Exception {
        allClean();
        LeakageV7.writePart(dir, "timing", List.of(new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "t1", LeakageV7.Outcome.SHARED, "loaded", true, false),
                new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "t2", LeakageV7.Outcome.SHARED, "loaded"),
                new LeakageV7.Probe("timing", LeakageV7.Kind.TIMING, "control", LeakageV7.Outcome.CONTROL_FIRED, "", false, true)), List.of(), List.of());
        JsonNode r = LeakageV7.join(dir);
        assertEquals("SHARED", r.path("verdict").asText());
        assertEquals(1, r.path("oneSidedCount").asInt());
        assertEquals("t1", r.path("oneSided").get(0).path("probe").asText());
        String md = Files.readString(dir.resolve("leakage-v7.md"));
        assertTrue(md.contains("(1 one-sided)") && md.contains("## One-sided undecided probes") && md.contains("**timing** t1"), md);
    }

    @Test
    void onlyTimingIsExcusedFromAFiredControlBySharedProbes() {
        allClean();
        LeakageV7.writePart(dir, "shelves", List.of(new LeakageV7.Probe("shelves", LeakageV7.Kind.LEAKAGE, "p", LeakageV7.Outcome.CLEAN, ""),
                new LeakageV7.Probe("shelves", LeakageV7.Kind.TIMING, "s", LeakageV7.Outcome.SHARED, "loaded")), List.of(), List.of());
        JsonNode r = LeakageV7.join(dir);
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals("shelves", r.path("familiesWithoutAControl").get(0).asText());
    }

    @Test
    void noPartAtAllIsNotRun() throws Exception {
        assertEquals("NOTRUN", LeakageV7.join(dir).path("verdict").asText());
        assertEquals("NOTRUN\n", verdictFile());
    }
}
