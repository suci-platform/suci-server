// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.gate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import com.ash.suci.llm.Hashes;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S18 §7 as signatures: eight blocking items, a missing file NOT_RUN, one commit, leakage verdicts read, no bench folder read; and the S18
 * review's hardening (B4): HEAD on a clean tree, each verdict file by its SHA-256 and commit, SHARED only from timed versions after three
 * attempts with LIMITS lines, twelve stops on both systems, item 2 NOT_RUN without v11 and v12.
 */
class R3GateTest {

    @TempDir
    Path dir;

    static void write(Path f, String s) throws Exception {
        Files.createDirectories(f.getParent());
        Files.writeString(f, s, StandardCharsets.UTF_8);
    }

    static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /** A repository folder holding leakage v11 and v12 and a LIMITS file with one undecided probe's line. */
    Path repo() throws Exception {
        Path repo = dir.resolve("repo");
        write(repo.resolve("java/suci-eval/bin/leakage-v11.sh"), "#!/bin/sh\n");
        write(repo.resolve("java/suci-eval/bin/leakage-v12.sh"), "#!/bin/sh\n");
        write(repo.resolve("docs/LIMITS.md"), "- **`leakage-v7:t1`** undecided on the shared machine.\n");
        return repo;
    }

    /** Every item passing on commit abc, v7 SHARED after three attempts with its LIMITS line, item-2 naming each verdict file. */
    void evidence(Path ev) throws Exception {
        Map<String, Object> verdicts = new LinkedHashMap<>();
        for (String v : R3Gate.LEAKAGE_VERDICTS) {
            String word = v.contains("v7") ? "SHARED\n" : "PASS\n";
            write(ev.resolve("leakage").resolve(v), word);
            Map<String, Object> one = new LinkedHashMap<>(Map.of("sha256", Hashes.sha256(word.getBytes(StandardCharsets.UTF_8)), "commit", "abc"));
            if (v.contains("v7")) {
                one.put("attempts", 3);
                one.put("limits", List.of("leakage-v7:t1"));
            }
            verdicts.put(v, one);
        }
        for (int n = 1; n <= 8; n++) {
            Map<String, Object> figures = new LinkedHashMap<>(Map.of("n", n));
            if (n == 2) {
                figures.put("verdicts", verdicts);
            }
            if (n == 5) {
                figures.put("linux", Map.of("stops", 12, "passed", 12));
                figures.put("windows", Map.of("stops", 12, "passed", 12));
            }
            write(ev.resolve("item-" + n + ".json"), JSON.writeValueAsString(Map.of("pass", true, "commit", "abc", "figures", figures)));
        }
    }

    @Test
    void nothingLeftMeansEightItemsNotRun() throws Exception {
        List<GateChecks.Item> items = R3Gate.items(dir, "abc", repo());
        assertEquals(8, items.size());
        assertTrue(items.stream().allMatch(i -> i.status().equals("NOT_RUN")), items.toString());
    }

    @Test
    void everyItemPassesOnlyOnTheTagsCommitWithEveryLeakageVerdict() throws Exception {
        Path ev = Files.createDirectories(dir.resolve("ev")), repo = repo();
        evidence(ev);
        List<GateChecks.Item> items = R3Gate.items(ev, "abc", repo);
        assertTrue(items.stream().allMatch(GateChecks.Item::passed), items.toString());
        assertTrue(items.get(1).figures().get("timing").toString().startsWith("SHARED"));

        write(ev.resolve("item-3.json"), "{\"pass\":true,\"commit\":\"def\"}");
        assertEquals("FAIL", R3Gate.items(ev, "abc", repo).get(2).status(), "a step on another commit is not the tag's evidence");
        write(ev.resolve("leakage").resolve("leakage-v12.verdict"), "VOID\n");
        assertEquals("FAIL", R3Gate.items(ev, "abc", repo).get(1).status());
        Files.delete(ev.resolve("leakage").resolve("leakage-v12.verdict"));
        assertEquals("NOT_RUN", R3Gate.items(ev, "abc", repo).get(1).status());
        write(ev.resolve("item-3.json"), "{\"pass\":false,\"commit\":\"abc\"}");
        assertEquals(List.of("The step reports that it did not pass."), R3Gate.items(ev, "abc", repo).get(2).failures());
    }

    @Test
    void aVerdictFileIsCheckedByItsHashAndItsRunsCommit() throws Exception {
        Path ev = Files.createDirectories(dir.resolve("ev")), repo = repo();
        evidence(ev);
        write(ev.resolve("leakage").resolve("leakage-v9.verdict"), "PASS \n");       // another file than the one item-2 names
        assertTrue(R3Gate.items(ev, "abc", repo).get(1).failures().stream().anyMatch(f -> f.contains("leakage-v9.verdict is not the file")));
        evidence(ev);
        var item2 = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(Files.readString(ev.resolve("item-2.json")));
        ((com.fasterxml.jackson.databind.node.ObjectNode) item2.path("figures").path("verdicts").path("leakage-v8.verdict")).put("commit", "old");
        write(ev.resolve("item-2.json"), JSON.writeValueAsString(item2));
        assertEquals("FAIL", R3Gate.items(ev, "abc", repo).get(1).status(), "a verdict written on another commit");
    }

    @Test
    void sharedOnlyFromATimedVersionAfterThreeAttemptsWithItsLimitsLines() throws Exception {
        Path ev = Files.createDirectories(dir.resolve("ev")), repo = repo();
        evidence(ev);
        write(repo.resolve("docs/LIMITS.md"), "nothing here\n");
        assertTrue(R3Gate.items(ev, "abc", repo).get(1).failures().stream().anyMatch(f -> f.contains("docs/LIMITS.md does not hold it")));
        repo();
        write(ev.resolve("item-2.json"), Files.readString(ev.resolve("item-2.json")).replace("\"attempts\":3", "\"attempts\":2"));
        assertTrue(R3Gate.items(ev, "abc", repo).get(1).failures().stream().anyMatch(f -> f.contains("after 2 attempts")));
        evidence(ev);
        write(ev.resolve("leakage").resolve("leakage-v6.verdict"), "SHARED\n");
        assertTrue(R3Gate.items(ev, "abc", repo).get(1).failures().stream().anyMatch(f -> f.contains("leakage-v6.verdict says SHARED, and that version has no timing")));
    }

    @Test
    void itemTwoDoesNotRunWithoutLeakageV11AndV12() throws Exception {
        Path ev = Files.createDirectories(dir.resolve("ev")), repo = repo();
        evidence(ev);
        Files.delete(repo.resolve("java/suci-eval/bin/leakage-v12.sh"));
        assertEquals("NOT_RUN", R3Gate.items(ev, "abc", repo).get(1).status());
    }

    @Test
    void itemFiveNeedsTwelveStopsOnBothSystems() throws Exception {
        Path ev = Files.createDirectories(dir.resolve("ev")), repo = repo();
        evidence(ev);
        write(ev.resolve("item-5.json"), JSON.writeValueAsString(Map.of("pass", true, "commit", "abc", "figures",
                Map.of("linux", Map.of("stops", 12, "passed", 12), "windows", Map.of("stops", 12, "passed", 11)))));
        assertEquals("FAIL", R3Gate.items(ev, "abc", repo).get(4).status());
        write(ev.resolve("item-5.json"), "{\"pass\":true,\"commit\":\"abc\"}");
        assertEquals("FAIL", R3Gate.items(ev, "abc", repo).get(4).status(), "no figures is no twelve stops");
    }

    @Test
    void noItemReadsABenchFolder() throws Exception {
        Path bench = Files.createDirectories(dir.resolve("s12-bench"));
        assertThrows(IllegalArgumentException.class, () -> R3Gate.items(bench, "abc", dir));
        assertThrows(IllegalArgumentException.class, () -> R3Gate.items(Files.createDirectories(dir.resolve("bench").resolve("x")), "abc", dir));
    }

    static String git(Path repo, String... args) throws Exception {
        List<String> cmd = new java.util.ArrayList<>(List.of("git", "-C", repo.toString(), "-c", "user.name=gate-test", "-c", "user.email=gate-test@invalid",
                "-c", "commit.gpgsign=false"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), out);
        return out.strip();
    }

    @Test
    void theCommitIsRequiredAndMustBeHeadOnACleanTree() throws Exception {
        Path repo = repo();
        git(repo, "init", "-q");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "gate test");
        String head = git(repo, "rev-parse", "HEAD");
        Path ev = Files.createDirectories(dir.resolve("evidence")), out = dir.resolve("out");
        R3Gate gate = new R3Gate(System.out, System.err);
        assertEquals(2, gate.run(new String[] {"--out", out.toString(), "--repo", repo.toString(), "--evidence", ev.toString()}), "no --commit");
        assertEquals(2, gate.run(new String[] {"--out", out.toString(), "--repo", repo.toString(), "--evidence", ev.toString(), "--commit", "abc"}),
                "not HEAD");
        write(repo.resolve("docs/LIMITS.md"), "changed\n");
        assertEquals(2, gate.run(new String[] {"--out", out.toString(), "--repo", repo.toString(), "--evidence", ev.toString(), "--commit", head}),
                "a dirty tree");
        git(repo, "checkout", "-q", "--", ".");
        int code = gate.run(new String[] {"--out", out.toString(), "--repo", repo.toString(), "--evidence", ev.toString(), "--commit", head});
        assertEquals(1, code, "HEAD on a clean tree is judged, and fails while items did not run");
        assertTrue(Files.readString(out.resolve("report.md")).contains("r3-gate v1"));
        assertTrue(Files.isRegularFile(out.resolve("report.sig.json")));
        assertTrue(R3Gate.RULES.startsWith("r3-gate/1"));
    }
}
