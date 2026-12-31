// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Leakage v12 is v11 plus the {@code pilot} family (S18 §7, ruling 9), joined by v11's rules: a run of v11's families alone is a FAIL for v12
 * (the pilot family did not run); the pilot's planted tour stop is a named control (rule 6); a one-sided timing probe may be named in LIMITS
 * by v12's tag or by v11's.
 */
class LeakageV12Test {

    @TempDir
    Path dir;

    Path noLimits() {
        return dir.resolve("no-LIMITS.md");
    }

    void v11Clean() {
        for (String f : LeakageV11.FAMILIES) {
            LeakageV12.writePart(dir, f, LeakageV11Test.clean(f), List.of(), List.of());
        }
    }

    static List<LeakageV11.Probe> pilot(boolean control) {
        List<LeakageV11.Probe> out = new ArrayList<>();
        out.add(LeakageV11Test.probe("pilot", LeakageV11.Kind.LEAKAGE, "p1", LeakageV11.Outcome.CLEAN));
        if (control) {
            out.add(LeakageV11Test.control("pilot", "planted-tour", LeakageV11.Outcome.CONTROL_FIRED));
        }
        return out;
    }

    @Test
    void theFamiliesAreV11sAndPilot() {
        List<String> want = new ArrayList<>(LeakageV11.FAMILIES);
        want.add("pilot");
        assertEquals(want, LeakageV12.FAMILIES);
        assertEquals(List.of("planted-tour"), LeakageV12.CONTROLS.get("pilot"));
        assertEquals(LeakageV11.CONTROLS.get("erasure"), LeakageV12.CONTROLS.get("erasure"));
    }

    @Test
    void v11AndThePilotCleanPass() throws Exception {
        v11Clean();
        LeakageV12.writePart(dir, "pilot", pilot(true), List.of(), List.of());
        JsonNode r = LeakageV12.join(dir, noLimits());
        assertEquals("PASS", r.path("verdict").asText(), r.toString());
        assertEquals("v12", r.path("version").asText());
        assertEquals("PASS\n", Files.readString(dir.resolve(LeakageV12.VERDICT), StandardCharsets.UTF_8));
        assertTrue(Files.readString(dir.resolve(LeakageV12.MARKDOWN)).startsWith("# Leakage suite v12\n\n**Pass.**"));
    }

    @Test
    void v11AloneIsAFailForV12() {
        v11Clean();
        JsonNode r = LeakageV12.join(dir, noLimits());
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals("pilot", r.path("missingFamilies").get(0).asText());
    }

    @Test
    void thePlantedTourStopIsANamedControl() {
        v11Clean();
        LeakageV12.writePart(dir, "pilot", pilot(false), List.of(), List.of());
        JsonNode r = LeakageV12.join(dir, noLimits());
        assertEquals("FAIL", r.path("verdict").asText());
        assertEquals("pilot", r.path("familiesWithoutAControl").get(0).asText());
    }

    @Test
    void aOneSidedTimingProbeMayBeNamedByV11sTagOrV12s() throws Exception {
        v11Clean();
        LeakageV12.writePart(dir, "pilot", pilot(true), List.of(), List.of());
        LeakageV12.writePart(dir, "timing", List.of(LeakageV11Test.shared("t2", true), LeakageV11Test.twice(LeakageV11.Outcome.CONTROL_FIRED)), List.of(),
                List.of());
        assertEquals("VOID", LeakageV12.join(dir, noLimits()).path("verdict").asText());
        Path limits = dir.resolve("LIMITS.md");
        Files.writeString(limits, "- A search with 10,000 walled passages, one-sided on a shared machine (leakage-v11:t2).\n");
        assertEquals("SHARED", LeakageV12.join(dir, limits).path("verdict").asText());
        Files.writeString(limits, "- The same (leakage-v12:t2).\n");
        assertEquals("SHARED", LeakageV12.join(dir, limits).path("verdict").asText());
    }
}
