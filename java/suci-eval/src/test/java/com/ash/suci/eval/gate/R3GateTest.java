// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.gate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S18 §7 as signatures: eight blocking items, a missing file NOT_RUN, one commit, leakage verdicts read, no bench folder read. */
class R3GateTest {

    @TempDir
    Path dir;

    static void write(Path f, String s) throws Exception {
        Files.createDirectories(f.getParent());
        Files.writeString(f, s, StandardCharsets.UTF_8);
    }

    @Test
    void nothingLeftMeansEightItemsNotRun() throws Exception {
        List<GateChecks.Item> items = R3Gate.items(dir, "abc");
        assertEquals(8, items.size());
        assertTrue(items.stream().allMatch(i -> i.status().equals("NOT_RUN")), items.toString());
    }

    @Test
    void everyItemPassesOnlyOnTheTagsCommitWithEveryLeakageVerdict() throws Exception {
        for (int n = 1; n <= 8; n++) {
            write(dir.resolve("item-" + n + ".json"), "{\"pass\":true,\"commit\":\"abc\",\"figures\":{\"n\":" + n + "}}");
        }
        for (String v : R3Gate.LEAKAGE_VERDICTS) {
            write(dir.resolve("leakage").resolve(v), v.contains("v7") ? "SHARED\n" : "PASS\n");
        }
        List<GateChecks.Item> items = R3Gate.items(dir, "abc");
        assertTrue(items.stream().allMatch(GateChecks.Item::passed), items.toString());
        assertTrue(items.get(1).figures().get("timing").toString().startsWith("SHARED"));

        write(dir.resolve("item-5.json"), "{\"pass\":true,\"commit\":\"def\"}");
        assertEquals("FAIL", R3Gate.items(dir, "abc").get(4).status(), "a step on another commit is not the tag's evidence");
        write(dir.resolve("leakage").resolve("leakage-v12.verdict"), "VOID\n");
        assertEquals("FAIL", R3Gate.items(dir, "abc").get(1).status());
        Files.delete(dir.resolve("leakage").resolve("leakage-v12.verdict"));
        assertEquals("NOT_RUN", R3Gate.items(dir, "abc").get(1).status());
        write(dir.resolve("item-3.json"), "{\"pass\":false,\"commit\":\"abc\"}");
        assertEquals(List.of("The step reports that it did not pass."), R3Gate.items(dir, "abc").get(2).failures());
    }

    @Test
    void noItemReadsABenchFolder() throws Exception {
        Path bench = Files.createDirectories(dir.resolve("s12-bench"));
        assertThrows(IllegalArgumentException.class, () -> R3Gate.items(bench, "abc"));
        assertThrows(IllegalArgumentException.class, () -> R3Gate.items(Files.createDirectories(dir.resolve("bench").resolve("x")), "abc"));
    }

    @Test
    void theReportIsSignedAndFailsWhileAnItemDidNotRun() throws Exception {
        Path out = dir.resolve("out");
        int code = new R3Gate(System.out, System.err).run(new String[] {"--out", out.toString(), "--repo", dir.toString(), "--evidence",
                Files.createDirectories(dir.resolve("evidence")).toString(), "--commit", "abc"});
        assertEquals(1, code);
        assertTrue(Files.readString(out.resolve("report.md")).contains("r3-gate v1"));
        assertTrue(Files.isRegularFile(out.resolve("report.sig.json")));
        assertTrue(R3Gate.RULES.startsWith("r3-gate/1"));
    }
}
