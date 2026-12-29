// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.gate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.eval.exam.ExamReport;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.trust.sign.SigningKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The R2 gate on small fixtures: a fake 10k bench, leakage result, parts, test reports and build results. Everything green gives PASSED, exit 0
 * and a report whose signature verifies with the exam's purpose; each blocking failure gives FAILED and exit 1 with its one sentence.
 */
class R2GateTest {

    static final ObjectMapper JSON = new ObjectMapper();
    @TempDir
    Path dir;

    // -------------------------------------------------------------------------------------------------------------------------- fixtures

    Path repo() throws Exception {
        Path r = dir.resolve("repo");
        Files.createDirectories(r.resolve("docs"));
        Files.createDirectories(r.resolve("db"));
        Files.writeString(r.resolve("db/suci-schema.sql"), SchemaFile.text(), StandardCharsets.UTF_8);
        Files.writeString(r.resolve("docs/LIMITS.md"), "# Limits\n\n- At 10M, 200 ms p95 is not shown; it is measured at 10k only.\n"
                + "- Agent class (36,000 passages): fused p95 412 ms at 10k, a stated limit.\n", StandardCharsets.UTF_8);
        Files.writeString(r.resolve("docs/SIZING.md"), "# Sizing\n\nSearch meets 200 ms p95 when the tables fit in memory. Measured at 10k passages.\n",
                StandardCharsets.UTF_8);
        Files.writeString(r.resolve("CHANGELOG.md"), "# Changelog\n\n## Release 2\n\n- Search at 10k.\n", StandardCharsets.UTF_8);
        return r;
    }

    Path leakage(boolean pass) throws Exception {
        Path l = dir.resolve("out/leakage");
        Files.createDirectories(l);
        ObjectNode n = JSON.createObjectNode().put("pass", pass).put("findingCount", pass ? 0 : 1).put("errorCount", 0);
        ObjectNode fams = n.putObject("families");
        for (String f : List.of("feed", "cards-exams", "store", "search")) {
            fams.putObject(f).put("probes", 5).put("findings", 0).put("errors", 0).put("controlFired", true);
        }
        if (!pass) {
            n.putArray("findings").addObject().put("family", "feed").put("probe", "countsHidden").put("detail", "a count included a hidden event");
        }
        n.putArray("residuals").addObject().put("family", "store").put("name", "hidden term").put("detail", "K-S with the paired shift")
                .putObject("figures").put("ksD", 0.08).put("pairedShiftMs", 0.2);
        n.putArray("measurements");
        Files.writeString(l.resolve("leakage-v6.json"), n.toPrettyString());
        return l;
    }

    ObjectNode cell(double p95, long n, long late) {
        return JSON.createObjectNode().put("n", n).put("p95Ms", p95).put("searchesWithALateLane", late);
    }

    Path bench(String verdict, Consumer<ObjectNode> edit) throws Exception {
        Path b = dir.resolve("bench");
        Files.createDirectories(b);
        ObjectNode root = JSON.createObjectNode();
        ObjectNode st = root.putArray("stages").addObject().put("passages", 10_000);
        ObjectNode now = st.putObject("now").putObject("8 clients");
        for (String cls : List.of("whole", "0.1%", "30k", "agent", "60%")) {
            ObjectNode c = now.putObject(cls);
            double p = cls.equals("agent") ? 412 : cls.equals("60%") ? 900 : 120;
            for (String mode : List.of("words", "meaning", "fused")) {
                c.set(mode, cell(p, 400, 0));
            }
        }
        ObjectNode recall = st.putObject("recallAt10");
        recall.putObject("whole").put("route", "unfiltered").put("ef200", 0.93).put("ef400", 0.97);
        recall.putObject("0.1%").put("route", "exact").put("rerank400", 0.95).put("rerank1000", 1.0);
        recall.putObject("deny-heavy").put("route", "refused");
        recall.put("efSearch", "200: the smallest").put("vectors", "real, in-server");
        st.putObject("settingsFromThisRun").put("suci.search.ef-search", 200).put("suci.search.as-of-most-documents", 960);
        ObjectNode leak = st.putObject("leakage").put("copyMs", 1000);
        leak.putObject("words scope").put("verdict", "pass");
        leak.putObject("meaning exact").put("verdict", "pass");
        ObjectNode cap = st.putObject("asOf").putObject("cap").put("documents", 960);
        cap.putObject("fusedP95ByDocuments").put("80", 400).put("960", 2700).put("2000", 5200);
        st.putObject("queryEmbedding").put("p95Ms", 15);
        if (edit != null) {
            edit.accept(st);
        }
        Files.writeString(b.resolve("search-bench-1m.json"), root.toPrettyString());
        Files.writeString(b.resolve("search-bench-1m.json.verdict"), verdict + "\n");
        return b;
    }

    Path parts(Consumer<Map<String, Map<String, Object>>> edit) {
        Path p = dir.resolve("out/parts");
        Map<String, Map<String, Object>> all = new LinkedHashMap<>();
        List<Object> runs = List.of(Map.of("workers", 1, "outputSha256", "aa"), Map.of("workers", 4, "outputSha256", "aa"),
                Map.of("workers", 8, "outputSha256", "aa"));
        all.put("determinism", new LinkedHashMap<>(Map.of("tier1", Map.of("exam", "t1-rules", "runs", runs), "tier2", Map.of("exam", "t2-entities", "runs", runs))));
        all.put("feed", new LinkedHashMap<>(Map.of("positions", 2_000, "committedEvents", 1_950, "rolledBackPositions", 50, "outOfOrderCommits", 300,
                "seconds", 4.0, "straight", Map.of("told", 1_950, "lost", 0, "duplicates", 0, "unknown", 0), "resume",
                Map.of("kills", 3, "replayed", 120, "lost", 0, "notDuplicates", 0, "unknown", 0), "longTransaction",
                Map.of("position", 900, "heldMs", 1500, "maxPositionWhileHeld", 899, "waited", true, "told", 1))));
        Map<String, Object> model = new LinkedHashMap<>(Map.of("model", "multilingual-e5-small", "kind", "EMBED", "card", true, "hashMatches", true,
                "approved", true, "gateOpen", true, "exam", Map.of("verified", true, "verdict", "PASSED", "fixture", false)));
        all.put("models", new LinkedHashMap<>(Map.of("models", List.of(model), "swap", Map.of("refused", true, "sentence", "Held: no APPROVED model card"))));
        if (edit != null) {
            edit.accept(all);
        }
        all.forEach((k, v) -> GateParts.write(p, k, v));
        return p;
    }

    Path conformance(String failing) throws Exception {
        Path c = dir.resolve("out/conformance");
        Files.createDirectories(c);
        for (String s : GateChecks.CONFORMANCE) {
            int f = s.equals(failing) ? 1 : 0;
            Files.writeString(c.resolve("TEST-com.ash.suci.x." + s + ".xml"), "<?xml version=\"1.0\"?><testsuite name=\"com.ash.suci.x." + s
                    + "\" tests=\"4\" failures=\"" + f + "\" errors=\"0\" skipped=\"0\"></testsuite>");
        }
        return c;
    }

    record Ran(int code, String out, JsonNode report) {
        JsonNode item(int n) {
            return report.path("items").get(n - 1);
        }
    }

    Ran gate(Map<String, String> extra) throws Exception {
        Map<String, String> o = new LinkedHashMap<>();
        o.put("out", dir.resolve("out").toString());
        o.put("repo", dir.resolve("repo").toString());
        o.put("bench-dir", dir.resolve("bench").toString());
        o.put("min-feed-positions", "2000");
        o.put("commit", "abc123");
        o.put("maven-verify", "0");
        o.put("console-pytest", "0");
        o.put("ml-pytest", "0");
        Path junit = dir.resolve("testdata.xml");
        Files.writeString(junit, "<testsuites><testsuite name=\"pytest\" tests=\"12\" failures=\"0\" errors=\"0\" skipped=\"1\"/></testsuites>");
        o.put("testdata-pytest", junit.toString());
        o.putAll(extra);
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        int code = new R2Gate(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8)).run(R2Gate.args(o));
        Path report = dir.resolve("out/report.json");
        return new Ran(code, out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8),
                Files.exists(report) ? JSON.readTree(report.toFile()) : null);
    }

    void green() throws Exception {
        repo();
        leakage(true);
        bench("QUIET", null);
        parts(null);
        conformance(null);
    }

    // ----------------------------------------------------------------------------------------------------------------------------- tests

    @Test
    void everythingGreenPassesAndTheReportIsASignedLibraryExamReport() throws Exception {
        green();
        Ran r = gate(Map.of());
        assertEquals(0, r.code(), r.out());
        assertEquals("PASSED", r.report().path("verdict").asText());
        assertEquals("r2-gate", r.report().path("exam").path("id").asText());
        assertEquals("suci-library-exam/1", r.report().path("format").asText());
        assertEquals(7, r.report().path("items").size());
        assertTrue(r.report().path("corpus").path("inputs").size() >= 6, "the report names what it read");
        assertEquals(0.08, r.item(5).path("figures").path("ksResiduals").get(0).path("figures").path("ksD").asDouble(), "K-S is recorded");
        JsonNode sig = JSON.readTree(dir.resolve("out/report.sig.json").toFile());
        assertEquals(ExamReport.PURPOSE, sig.path("purpose").asText());
        Base64.Decoder b64 = Base64.getDecoder();
        SigningKey.PublicKeys keys = new SigningKey.PublicKeys(sig.path("keyId").asText(), b64.decode(sig.path("mlDsaPublic").asText()),
                b64.decode(sig.path("ed25519Public").asText()));
        String canonical = Files.readString(dir.resolve("out/report.json"));
        assertTrue(ExamReport.verify(keys, canonical, b64.decode(sig.path("signature").asText())));
        assertFalse(ExamReport.verify(keys, canonical.replace("PASSED", "FAILED"), b64.decode(sig.path("signature").asText())));
        String md = Files.readString(dir.resolve("out/report.md"));
        assertTrue(md.contains("**Verdict: PASSED**") && md.contains("| 7 | PASS |"), md);
    }

    @Test
    void aLeakageFindingFailsItemOne() throws Exception {
        green();
        leakage(false);
        Ran r = gate(Map.of());
        assertEquals(1, r.code());
        assertEquals("FAIL", r.item(1).path("status").asText());
        assertTrue(r.item(1).path("failures").toString().contains("countsHidden"));
    }

    @Test
    void searchFailsOnAMissedClassAFindingLateLanesAndLowRecall() throws Exception {
        green();
        bench("QUIET", st -> {
            ((ObjectNode) st.path("now").path("8 clients").path("30k")).set("fused", cell(260, 400, 0));
            ((ObjectNode) st.path("leakage")).putObject("as of").put("verdict", "FAIL (paired shift 3.1 ms, median shift 3 ms, gate 0.5 ms)");
            ((ObjectNode) st.path("recallAt10").path("whole")).put("ef200", 0.85);
            ((ObjectNode) st.path("now").path("8 clients").path("whole")).set("words", cell(120, 400, 5));
        });
        Ran r = gate(Map.of());
        assertEquals(1, r.code());
        String why = r.item(2).path("failures").toString();
        assertTrue(why.contains("The class 30k has a fused p95 of 260 ms and LIMITS does not name it"), why);
        assertTrue(why.contains("Leakage finding at 10k"), why);
        assertTrue(why.contains("recall@10 is 0.85"), why);
        assertTrue(why.contains("5 of 3600"), why);
    }

    @Test
    void aSharedRunPassesAndSaysSoWithLateLanesRecordedOnly() throws Exception {
        green();
        bench("SHARED now whole fused", st -> ((ObjectNode) st.path("now").path("8 clients").path("whole")).set("words", cell(120, 400, 5)));
        Ran r = gate(Map.of());
        assertEquals(0, r.code(), r.out());
        assertEquals("measured on a shared machine, 10k passages", r.item(2).path("figures").path("note").asText());
        assertEquals("SHARED now whole fused", r.item(2).path("figures").path("machine").asText());
        assertEquals(5, r.item(2).path("figures").path("lateLane").path("withALateLane").asInt());
    }

    @Test
    void aMissingOrUnknownVerdictFails() throws Exception {
        green();
        bench("UNKNOWN: no /proc", null);
        assertTrue(gate(Map.of()).item(2).path("failures").toString().contains("no usable machine verdict"));
        Files.delete(dir.resolve("bench/search-bench-1m.json.verdict"));
        assertTrue(gate(Map.of()).item(2).path("failures").toString().contains("MISSING"));
    }

    @Test
    void aHeldClassThatMissesPassesWhenLimitsNamesItWithItsFigure() throws Exception {
        green();
        bench("QUIET", st -> ((ObjectNode) st.path("now").path("8 clients").path("30k")).set("fused", cell(260, 400, 0)));
        Files.writeString(dir.resolve("repo/docs/LIMITS.md"), "\n- The 30k class misses: fused p95 260 ms at 10k.\n", java.nio.file.StandardOpenOption.APPEND);
        Ran r = gate(Map.of());
        assertEquals(0, r.code(), r.out());
        assertTrue(r.item(2).path("figures").path("heldTo200ms").path("30k").path("namedInLimits").asBoolean());
    }

    @Test
    void aDocumentClaimingMoreThan10kBlocksAndTheRepositoryDocumentsDoNot() throws Exception {
        green();
        Files.writeString(dir.resolve("repo/docs/SIZING.md"), "\nSearch meets 200 ms p95 at 10M passages.\n", java.nio.file.StandardOpenOption.APPEND);
        Ran r = gate(Map.of());
        assertEquals(1, r.code());
        assertTrue(r.item(2).path("failures").toString().contains("docs/SIZING.md:5"), r.item(2).toString());
        DocsClaims.Result real = DocsClaims.check(Path.of("../.."));
        assertEquals(List.of(), real.claims(), "the repository's own documents claim nothing past 10k");
        assertTrue(real.limitsStatesIt());
        assertTrue(DocsClaims.claims("Search answers in 200 ms p95 at any size."));
        assertFalse(DocsClaims.claims("At 10M, 200 ms p95 is not shown; it is measured at 10k only."));
        assertTrue(DocsClaims.claims("Search answers in 200 ms p95 at 1M passages."));
        assertTrue(DocsClaims.claims("Search meets 200 ms p95 for carved scopes up to about 30,000 passages."));
        assertFalse(DocsClaims.claims("200 ms p95 is shown at 10,000 passages."));
        assertFalse(DocsClaims.claims("Refused over 2,000,000 passages; 200 ms p95 is shown at 10k only."));
    }

    @Test
    void feedModelsDeterminismAndConformanceFailures() throws Exception {
        green();
        parts(all -> {
            all.get("feed").put("straight", Map.of("told", 1_949, "lost", 1, "duplicates", 0, "unknown", 0));
            all.get("determinism").put("tier2", Map.of("notRun", "no Tier 2 worker was given (--tier2-endpoint)."));
            all.get("models").put("swap", Map.of("refused", false));
            all.get("models").put("models", List.of(Map.of("model", "gliner_medium-v2.1", "card", false), Map.of("model", "e5", "card", true, "hashMatches",
                    true, "approved", true, "gateOpen", true, "exam", Map.of("verified", true, "verdict", "PASSED", "fixture", true))));
        });
        conformance("FusekiLeakageTest");
        Ran r = gate(Map.of());
        assertEquals(1, r.code());
        assertTrue(r.item(4).path("failures").toString().contains("lost 1 events"));
        assertTrue(r.item(3).path("failures").toString().contains("Tier 2 was not run"));
        String models = r.item(6).path("failures").toString();
        assertTrue(models.contains("gliner_medium-v2.1 is in use and has no model card"), models);
        assertTrue(models.contains("test fixture"), models);
        assertTrue(models.contains("swap without a card was not refused"), models);
        assertTrue(r.item(5).path("failures").toString().contains("FusekiLeakageTest was not green"));
    }

    @Test
    void aFeedBelow1MAMissingPartAndARedBuildBlock() throws Exception {
        green();
        Files.delete(dir.resolve("out/parts/models.json"));
        Ran r = gate(Map.of("min-feed-positions", "1000000", "maven-verify", "1"));
        assertEquals(1, r.code());
        assertTrue(r.item(4).path("failures").toString().contains("not 1000000"));
        assertEquals("NOT_RUN", r.item(6).path("status").asText());
        assertTrue(r.item(7).path("failures").toString().contains("Full Maven verify was not green: exit 1"));
    }

    @Test
    void aPartBuiltFromAnotherSchemaIsNotAFreshDatabaseOfThisOne() throws Exception {
        green();
        Files.writeString(dir.resolve("repo/db/suci-schema.sql"), SchemaFile.text() + "\n-- changed\n");
        Ran r = gate(Map.of());
        assertEquals(1, r.code());
        assertTrue(r.item(3).path("failures").toString().contains("schema other than db/suci-schema.sql"));
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "SUCI_TEST_S3_ENDPOINT", matches = ".+")
    void aComplianceLockedTestBucketIsReportedNotCounted() {
        CleanupCheck.Result r = CleanupCheck.check(List.of(), "postgres", "", System.getenv("SUCI_TEST_S3_ENDPOINT"), System.getenv("SUCI_TEST_S3_ACCESS_KEY"),
                System.getenv("SUCI_TEST_S3_SECRET_KEY"), null);
        assertEquals(List.of(), r.notChecked());
        if (!r.locked().isEmpty()) {
            assertTrue((Integer) r.locked().get("count") > 0);
            assertTrue(java.time.Instant.parse((String) r.locked().get("latestExpiry")).isAfter(java.time.Instant.now()), r.locked().toString());
            assertTrue(r.notes().stream().anyMatch(n -> n.contains("compliance lock")), r.notes().toString());
        }
        System.out.println("buckets: left " + r.left() + "; locked " + r.locked());
    }

    @Test
    void aBadOptionIsOneSentenceAndExitTwo() throws Exception {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = new R2Gate(new PrintStream(new ByteArrayOutputStream()), new PrintStream(err, true, StandardCharsets.UTF_8)).run(new String[] {"--out"});
        assertEquals(2, code);
        assertEquals("The option --out needs a value.", err.toString(StandardCharsets.UTF_8).strip());
    }
}
