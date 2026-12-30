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

/**
 * How the v8 parts join into one verdict: PASS only with every family clean and controlled; SHARED never passes, never hides a finding, and
 * counts only under the S16 ruling 6 (the planted shift of twice the gate found, every one-sided probe named in LIMITS); otherwise VOID.
 */
class LeakageV8Test {

    @TempDir
    Path dir;

    /** No LIMITS file at all, unless a test writes one. */
    Path noLimits() {
        return dir.resolve("no-LIMITS.md");
    }

    static LeakageV8.Probe probe(String family, LeakageV8.Kind kind, String name, LeakageV8.Outcome o) {
        return new LeakageV8.Probe(family, kind, name, o, "");
    }

    static LeakageV8.Probe shared(String key, boolean oneSided) {
        return new LeakageV8.Probe("timing", LeakageV8.Kind.TIMING, "LeakageV8TimingTest." + key, key, LeakageV8.Outcome.SHARED, "loaded", oneSided, false);
    }

    static LeakageV8.Probe twice(LeakageV8.Outcome o) {
        return new LeakageV8.Probe("timing", LeakageV8.Kind.TIMING, "LeakageV8TimingTest.twice", "planted-2x", o, "", false, true);
    }

    static List<LeakageV8.Probe> clean(String family) {
        if (family.equals("timing")) {
            return List.of(probe(family, LeakageV8.Kind.TIMING, "ks1", LeakageV8.Outcome.CLEAN), twice(LeakageV8.Outcome.CONTROL_FIRED));
        }
        return List.of(probe(family, LeakageV8.Kind.LEAKAGE, family + " probe", LeakageV8.Outcome.CLEAN),
                probe(family, LeakageV8.Kind.LEAKAGE, family + " control", LeakageV8.Outcome.CONTROL_FIRED));
    }

    void allClean() {
        for (String f : LeakageV8.FAMILIES) {
            LeakageV8.writePart(dir, f, clean(f), List.of(), List.of());
        }
    }

    JsonNode join() {
        return LeakageV8.join(dir, noLimits());
    }

    String verdictFile() throws Exception {
        return Files.readString(dir.resolve(LeakageV8.VERDICT), StandardCharsets.UTF_8);
    }

    @Test
    void everyFamilyCleanAndControlledPasses() throws Exception {
        allClean();
        JsonNode r = join();
        assertEquals("PASS", r.path("verdict").asText());
        assertTrue(r.path("pass").asBoolean());
        assertTrue(r.path("plantedTwiceGateShiftDetected").asBoolean());
        assertEquals("PASS\n", verdictFile());
        assertTrue(Files.readString(dir.resolve(LeakageV8.MARKDOWN)).startsWith("# Leakage suite v8\n\n**Pass.**"));
    }

    @Test
    void aSharedProbeWithThePlantedShiftFoundIsShared() throws Exception {
        allClean();
        LeakageV8.writePart(dir, "timing", List.of(shared("ks3", false), twice(LeakageV8.Outcome.CONTROL_FIRED)), List.of(), List.of());
        JsonNode r = join();
        assertEquals("SHARED", r.path("verdict").asText());
        assertEquals("SHARED\n", verdictFile());
        assertFalse(r.path("pass").asBoolean());
        assertEquals(0, r.path("findingCount").asInt());
        assertEquals(1, r.path("sharedCount").asInt());
    }

    @Test
    void aSharedRunWhosePlantedShiftOfTwiceTheGateWentUndetectedIsVoid() throws Exception {
        allClean();
        LeakageV8.writePart(dir, "timing", List.of(shared("ks3", false), twice(LeakageV8.Outcome.SHARED)), List.of(), List.of());
        JsonNode r = join();
        assertEquals("VOID", r.path("verdict").asText());
        assertEquals("VOID\n", verdictFile());
        assertFalse(r.path("plantedTwiceGateShiftDetected").asBoolean());
        assertTrue(Files.readString(dir.resolve(LeakageV8.MARKDOWN)).contains("**Void: not a pass.**"));
    }

    @Test
    void aOneSidedSharedProbeWithoutALimitsLineIsVoidAndWithOneIsShared() throws Exception {
        allClean();
        LeakageV8.writePart(dir, "timing", List.of(shared("ks5", true), twice(LeakageV8.Outcome.CONTROL_FIRED)), List.of(), List.of());
        JsonNode r = join();
        assertEquals("VOID", r.path("verdict").asText(), "no LIMITS line names ks5");
        assertEquals(1, r.path("oneSidedCount").asInt());
        assertEquals(1, r.path("oneSidedWithoutALimitsLine").asInt());
        assertTrue(Files.readString(dir.resolve(LeakageV8.MARKDOWN)).contains("`leakage-v8:ks5`"));

        Path limits = dir.resolve("LIMITS.md");
        Files.writeString(limits, "# Limits\n\n- Ticks with hidden Editions (leakage-v8:ks50) is another probe.\n");
        assertEquals("VOID", LeakageV8.join(dir, limits).path("verdict").asText(), "ks50 is not ks5");
        Files.writeString(limits, "# Limits\n\n- Ticks cost a probe per hidden Edition, measured one-sided on a shared machine (leakage-v8:ks5).\n");
        JsonNode listed = LeakageV8.join(dir, limits);
        assertEquals("SHARED", listed.path("verdict").asText());
        assertEquals(0, listed.path("oneSidedWithoutALimitsLine").asInt());
        assertEquals("SHARED\n", verdictFile());
    }

    @Test
    void aFindingFailsEvenBesideASharedProbe() throws Exception {
        allClean();
        List<LeakageV8.Probe> p = new ArrayList<>(clean("librarian"));
        p.add(probe("librarian", LeakageV8.Kind.LEAKAGE, "leak", LeakageV8.Outcome.FINDING));
        LeakageV8.writePart(dir, "librarian", p, List.of(), List.of());
        LeakageV8.writePart(dir, "timing", List.of(shared("ks1", true), twice(LeakageV8.Outcome.CONTROL_FIRED)), List.of(), List.of());
        JsonNode r = join();
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals("FAIL\n", verdictFile());
        assertEquals(1, r.path("findingCount").asInt());
    }

    @Test
    void aSharedOutcomeFromAProbeThatIsNotATimingProbeIsAnError() throws Exception {
        allClean();
        List<LeakageV8.Probe> p = new ArrayList<>(clean("timemachine"));
        p.add(probe("timemachine", LeakageV8.Kind.LEAKAGE, "aborted", LeakageV8.Outcome.SHARED));
        LeakageV8.writePart(dir, "timemachine", p, List.of(), List.of());
        JsonNode r = join();
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals(1, r.path("errorCount").asInt());
        assertEquals(0, r.path("sharedCount").asInt());
    }

    @Test
    void onlyTheTimingFamilyIsExcusedAControlWhileShared() throws Exception {
        allClean();
        LeakageV8.writePart(dir, "timing", List.of(shared("ks2", false), twice(LeakageV8.Outcome.SHARED)), List.of(), List.of());
        assertEquals("VOID", join().path("verdict").asText(), "timing without a fired control is excused while SHARED, and so VOID, not FAIL");
        LeakageV8.writePart(dir, "differential", List.of(probe("differential", LeakageV8.Kind.LEAKAGE, "d", LeakageV8.Outcome.CLEAN)), List.of(), List.of());
        JsonNode r = join();
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals("differential", r.path("familiesWithoutAControl").get(0).asText());
    }

    @Test
    void aMissingFamilyFails() {
        LeakageV8.writePart(dir, "librarian", clean("librarian"), List.of(), List.of());
        JsonNode r = join();
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals(3, r.path("missingFamilies").size());
    }

    @Test
    void aProbesOwnSharedFigureDoesNotMakeTheRunShared() throws Exception {
        allClean();
        LeakageV8.writePart(dir, "timing", clean("timing"), List.of(), List.of(new LeakageV8.Residual("timing", "ks1 K-S", "beside the gate",
                LeakageV8.figures("ksD", 0.12, "probeVerdict", "SHARED"))));
        assertEquals("PASS", join().path("verdict").asText());
        assertEquals("PASS\n", verdictFile());
        assertTrue(Files.readString(dir.resolve(LeakageV8.RESULT)).contains("\"probeVerdict\" : \"SHARED\""), "the probe's figure is still recorded");
    }

    @Test
    void noPartAtAllIsNotRun() throws Exception {
        assertEquals("NOTRUN", join().path("verdict").asText());
        assertEquals("NOTRUN\n", verdictFile());
    }

    @ParameterizedTest(name = "parts {0}, failed {1}, shared {2}, twice the gate {3}, one-sided listed {4}: {5}")
    @CsvSource({
            "false, false, false, false, false, NOTRUN",
            "false, true,  true,  true,  true,  NOTRUN",
            "true,  false, false, false, false, PASS",
            "true,  false, false, true,  true,  PASS",
            "true,  false, true,  true,  true,  SHARED",
            "true,  false, true,  true,  false, VOID",
            "true,  false, true,  false, true,  VOID",
            "true,  false, true,  false, false, VOID",
            "true,  true,  false, false, true,  FAIL",
            "true,  true,  true,  true,  true,  FAIL",
            "true,  true,  true,  false, false, FAIL"})
    void theVerdictOverEveryCombination(boolean anyPart, boolean failed, boolean shared, boolean twice, boolean listed, String want) {
        assertEquals(want, LeakageV8.verdict(anyPart, failed, shared, twice, listed));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource({"PASS, 0", "FAIL, 1", "NOTRUN, 2", "SHARED, 3", "VOID, 4", "nonsense, 1"})
    void theExitStatusOfEachVerdict(String verdict, int status) {
        assertEquals(status, LeakageV8.status(verdict));
    }
}
