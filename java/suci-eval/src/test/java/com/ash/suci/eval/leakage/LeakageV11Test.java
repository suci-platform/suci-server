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
 * How the v11 parts join into one verdict (design §8): PASS only with every family clean and every named control fired; SHARED never passes,
 * never hides a finding, and counts only under S16 ruling 6; otherwise VOID. New in v11: a named control that wrote no probe fails its family
 * even when another control of that family fired (rule 6); a SHARED from a probe that is not a timing probe is an ERROR (rule 7).
 */
class LeakageV11Test {

    @TempDir
    Path dir;

    Path noLimits() {
        return dir.resolve("no-LIMITS.md");
    }

    static LeakageV11.Probe probe(String family, LeakageV11.Kind kind, String name, LeakageV11.Outcome o) {
        return new LeakageV11.Probe(family, kind, name, o, "");
    }

    static LeakageV11.Probe control(String family, String key, LeakageV11.Outcome o) {
        return new LeakageV11.Probe(family, LeakageV11.Kind.LEAKAGE, family + " " + key, key, o, "", false, false);
    }

    static LeakageV11.Probe shared(String key, boolean oneSided) {
        return new LeakageV11.Probe("timing", LeakageV11.Kind.TIMING, "LeakageV11TimingTest." + key, key, LeakageV11.Outcome.SHARED, "loaded", oneSided, false);
    }

    static LeakageV11.Probe twice(LeakageV11.Outcome o) {
        return new LeakageV11.Probe("timing", LeakageV11.Kind.TIMING, "LeakageV11TimingTest.twice", "planted-2x", o, "", false, true);
    }

    /** A clean family: one clean probe and every control the family names, fired. */
    static List<LeakageV11.Probe> clean(String family) {
        if (family.equals("timing")) {
            return List.of(probe(family, LeakageV11.Kind.TIMING, "t1", LeakageV11.Outcome.CLEAN), twice(LeakageV11.Outcome.CONTROL_FIRED));
        }
        List<LeakageV11.Probe> out = new ArrayList<>();
        out.add(probe(family, LeakageV11.Kind.LEAKAGE, family + " probe", LeakageV11.Outcome.CLEAN));
        for (String key : LeakageV11.CONTROLS.get(family)) {
            out.add(control(family, key, LeakageV11.Outcome.CONTROL_FIRED));
        }
        return out;
    }

    void allClean() {
        for (String f : LeakageV11.FAMILIES) {
            LeakageV11.writePart(dir, f, clean(f), List.of(), List.of());
        }
    }

    JsonNode join() {
        return LeakageV11.join(dir, noLimits());
    }

    String verdictFile() throws Exception {
        return Files.readString(dir.resolve(LeakageV11.VERDICT), StandardCharsets.UTF_8);
    }

    @Test
    void theFamiliesAndTheirControlsAreTheDesigns() {
        assertEquals(List.of("wall", "breakglass", "hold", "certificate", "dsar", "erasure", "review", "timing"), LeakageV11.FAMILIES);
        assertEquals(LeakageV11.FAMILIES, List.copyOf(LeakageV11.CONTROLS.keySet()), "every family names its controls");
        assertEquals(3, LeakageV11.CONTROLS.get("erasure").size(), "one plant for each of e2, e4 and e5");
        assertEquals(2, LeakageV11.CONTROLS.get("breakglass").size());
        // rule 8, with v11 ruling 10: t4d is recorded and t4e carries the gate
        assertEquals(java.util.Set.of("r0", "r-totals", "r-sysadmin-dsar", "d9", "t4d"), LeakageV11.RECORDED);
    }

    @Test
    void everyFamilyCleanAndControlledPasses() throws Exception {
        allClean();
        JsonNode r = join();
        assertEquals("PASS", r.path("verdict").asText(), r.toString());
        assertEquals("v11", r.path("version").asText());
        assertTrue(r.path("pass").asBoolean());
        assertEquals("PASS\n", verdictFile());
        assertTrue(Files.readString(dir.resolve(LeakageV11.MARKDOWN)).startsWith("# Leakage suite v11\n\n**Pass.**"));
    }

    @ParameterizedTest(name = "{0}: {1} missing")
    @CsvSource({"erasure, planted-residue-lake", "erasure, planted-residue-logs", "breakglass, planted-unmarked", "breakglass, planted-through-wall"})
    void aNamedControlThatWroteNoProbeFailsItsFamilyThoughAnotherFired(String family, String gone) throws Exception {
        allClean();
        List<LeakageV11.Probe> p = new ArrayList<>(clean(family));
        p.removeIf(x -> x.key().equals(gone));
        LeakageV11.writePart(dir, family, p, List.of(), List.of());
        JsonNode r = join();
        assertEquals("FAIL", r.path("verdict").asText(), "rule 6: v10 was satisfied by any one fired control");
        assertEquals(family + ":" + gone, r.path("controlsThatWroteNoProbe").get(0).asText());
        assertFalse(r.path("families").path(family).path("controlFired").asBoolean());
        assertEquals(gone, r.path("families").path(family).path("controlsMissing").get(0).asText());
        assertEquals("FAIL\n", verdictFile());
        assertTrue(Files.readString(dir.resolve(LeakageV11.MARKDOWN)).contains("Named control that wrote no probe: " + family + ":" + gone));
    }

    @Test
    void aSilentNamedControlFails() {
        allClean();
        List<LeakageV11.Probe> p = new ArrayList<>(clean("erasure"));
        p.removeIf(x -> x.key().equals("planted-residue-tables"));
        p.add(control("erasure", "planted-residue-tables", LeakageV11.Outcome.CONTROL_SILENT));
        LeakageV11.writePart(dir, "erasure", p, List.of(), List.of());
        JsonNode r = join();
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals(1, r.path("findingCount").asInt(), "a silent control is a finding: the probes are blind");
        assertEquals(0, r.path("controlsThatWroteNoProbe").size(), "it wrote its probe");
    }

    @Test
    void aSharedProbeWithThePlantedShiftFoundIsShared() throws Exception {
        allClean();
        LeakageV11.writePart(dir, "timing", List.of(shared("t1", false), twice(LeakageV11.Outcome.CONTROL_FIRED)), List.of(), List.of());
        JsonNode r = join();
        assertEquals("SHARED", r.path("verdict").asText());
        assertEquals("SHARED\n", verdictFile());
        assertFalse(r.path("pass").asBoolean());
        assertEquals(1, r.path("sharedCount").asInt());
    }

    @Test
    void aSharedRunWhosePlantedShiftOfTwiceTheGateWentUndetectedIsVoid() throws Exception {
        allClean();
        LeakageV11.writePart(dir, "timing", List.of(shared("t1", false), twice(LeakageV11.Outcome.SHARED)), List.of(), List.of());
        JsonNode r = join();
        assertEquals("VOID", r.path("verdict").asText(), r.toString());
        assertEquals("VOID\n", verdictFile());
        assertFalse(r.path("plantedTwiceGateShiftDetected").asBoolean());
    }

    @Test
    void aOneSidedSharedProbeWithoutALimitsLineIsVoidAndWithOneIsShared() throws Exception {
        allClean();
        LeakageV11.writePart(dir, "timing", List.of(shared("t4e", true), twice(LeakageV11.Outcome.CONTROL_FIRED)), List.of(), List.of());
        JsonNode r = join();
        assertEquals("VOID", r.path("verdict").asText(), "no LIMITS line names t4e");
        assertEquals(1, r.path("oneSidedWithoutALimitsLine").asInt());
        assertTrue(Files.readString(dir.resolve(LeakageV11.MARKDOWN)).contains("`leakage-v11:t4e`"));

        Path limits = dir.resolve("LIMITS.md");
        Files.writeString(limits, "# Limits\n\n- Another probe (leakage-v11:t4ex) and a v10 one (leakage-v10:t4e).\n");
        assertEquals("VOID", LeakageV11.join(dir, limits).path("verdict").asText(), "t4ex is not t4e, and v10's tag is not v11's");
        Files.writeString(limits, "# Limits\n\n- An erasure refused by three matters against one, one-sided on a shared machine (leakage-v11:t4e).\n");
        JsonNode listed = LeakageV11.join(dir, limits);
        assertEquals("SHARED", listed.path("verdict").asText());
        assertEquals(0, listed.path("oneSidedWithoutALimitsLine").asInt());
        assertEquals("SHARED\n", verdictFile());
    }

    @Test
    void aFindingFailsEvenBesideASharedProbe() throws Exception {
        allClean();
        List<LeakageV11.Probe> p = new ArrayList<>(clean("wall"));
        p.add(probe("wall", LeakageV11.Kind.LEAKAGE, "w1", LeakageV11.Outcome.FINDING));
        LeakageV11.writePart(dir, "wall", p, List.of(), List.of());
        LeakageV11.writePart(dir, "timing", List.of(shared("t1", true), twice(LeakageV11.Outcome.CONTROL_FIRED)), List.of(), List.of());
        JsonNode r = join();
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals(1, r.path("findingCount").asInt());
    }

    @Test
    void aSharedOutcomeFromAProbeThatIsNotATimingProbeIsAnError() throws Exception {
        allClean();
        List<LeakageV11.Probe> p = new ArrayList<>(clean("dsar"));
        p.add(probe("dsar", LeakageV11.Kind.LEAKAGE, "d6", LeakageV11.Outcome.SHARED));
        LeakageV11.writePart(dir, "dsar", p, List.of(), List.of());
        JsonNode r = join();
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals(1, r.path("errorCount").asInt());
        assertEquals(0, r.path("sharedCount").asInt());
    }

    @Test
    void onlyTheTimingFamilyIsExcusedAControlWhileShared() throws Exception {
        allClean();
        LeakageV11.writePart(dir, "timing", List.of(shared("t1", false), twice(LeakageV11.Outcome.SHARED)), List.of(), List.of());
        assertEquals("VOID", join().path("verdict").asText(), "timing without a fired control is excused while SHARED, and so VOID, not FAIL");
        LeakageV11.writePart(dir, "hold", List.of(probe("hold", LeakageV11.Kind.LEAKAGE, "h1", LeakageV11.Outcome.CLEAN)), List.of(), List.of());
        JsonNode r = join();
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals("hold", r.path("familiesWithoutAControl").get(0).asText());
    }

    @Test
    void aMissingFamilyFails() {
        LeakageV11.writePart(dir, "wall", clean("wall"), List.of(), List.of());
        JsonNode r = join();
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals(LeakageV11.FAMILIES.size() - 1, r.path("missingFamilies").size());
    }

    @Test
    void aProbesOwnSharedFigureDoesNotMakeTheRunShared() throws Exception {
        allClean();
        LeakageV11.writePart(dir, "timing", clean("timing"), List.of(), List.of(new LeakageV11.Residual("timing", "t1 K-S", "beside the gate",
                LeakageV11.figures("ksD", 0.12, "probeVerdict", "SHARED"))));
        assertEquals("PASS", join().path("verdict").asText());
        assertEquals("PASS\n", verdictFile());
        assertTrue(Files.readString(dir.resolve(LeakageV11.RESULT)).contains("\"probeVerdict\" : \"SHARED\""), "the probe's figure is still recorded");
    }

    @Test
    void recordedProbesAreResidualsAndJudgeNothing() {
        allClean();
        LeakageV11.writePart(dir, "dsar-recorded", List.of(), List.of(new LeakageV11.Residual("dsar", "r-sysadmin-dsar", "recorded",
                LeakageV11.figures("words", 3)), new LeakageV11.Residual("dsar", "d9", "recorded", LeakageV11.figures("places", 0))), List.of());
        JsonNode r = join();
        assertEquals("PASS", r.path("verdict").asText());
        assertEquals(2, r.path("residuals").size());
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
            "true,  false, true,  true,  true,  SHARED",
            "true,  false, true,  true,  false, VOID",
            "true,  false, true,  false, true,  VOID",
            "true,  true,  false, false, true,  FAIL",
            "true,  true,  true,  true,  true,  FAIL"})
    void theVerdictOverEveryCombination(boolean anyPart, boolean failed, boolean shared, boolean twice, boolean listed, String want) {
        assertEquals(want, LeakageV11.verdict(anyPart, failed, shared, twice, listed));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource({"PASS, 0", "FAIL, 1", "NOTRUN, 2", "SHARED, 3", "VOID, 4", "nonsense, 1"})
    void theExitStatusOfEachVerdict(String verdict, int status) {
        assertEquals(status, LeakageV11.status(verdict));
    }
}
