// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.gate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.eval.exam.Corpus;
import com.ash.suci.eval.exam.Exam;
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
 * The R2 gate on small fixtures: a signed search exam report, leakage result, parts, test reports and build results. Everything green gives PASSED, exit 0
 * and a report whose signature verifies with the exam's purpose; each blocking failure gives FAILED and exit 1 with its one sentence.
 */
class R2GateTest {

    static final ObjectMapper JSON = new ObjectMapper();
    @TempDir
    Path dir;

    // -------------------------------------------------------------------------------------------------------------------------- fixtures

    static final String LINES = String.join("\n", DocsClaims.DEFERRED.stream().map(l -> "- " + l).toList()) + "\n";

    Path repo() throws Exception {
        Path r = dir.resolve("repo");
        Files.createDirectories(r.resolve("docs"));
        Files.createDirectories(r.resolve("db"));
        Files.writeString(r.resolve("db/suci-schema.sql"), SchemaFile.text(), StandardCharsets.UTF_8);
        Files.writeString(r.resolve("docs/LIMITS.md"), "# Limits\n\n" + LINES, StandardCharsets.UTF_8);
        Files.writeString(r.resolve("docs/SIZING.md"), "# Sizing\n\n" + LINES, StandardCharsets.UTF_8);
        Files.writeString(r.resolve("CHANGELOG.md"), "# Changelog\n\n## Release 2\n\n" + LINES, StandardCharsets.UTF_8);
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

    /** The search exam's report as the server writes it, signed; {@code edit} changes it before it is signed. */
    Path exam(Consumer<Map<String, Object>> edit) throws Exception {
        Path e = dir.resolve("evidence/search");
        Files.createDirectories(e);
        Corpus.Source src = Corpus.Source.classpath();
        Exam exam = Exam.load(src, "search-scenarios");
        int n = exam.searchItems().size();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("exam", Map.of("id", exam.id(), "version", exam.version(), "kind", "SEARCH", "sha256", exam.sha256()));
        body.put("corpus", Map.of("sha256", Corpus.open(src, exam.corpusLock()).sha256(), "files", 1));
        body.put("subject", "Search over o=Library Exam");
        body.put("verdict", "PASSED");
        body.put("scores", Map.of("recallAtK", 0.9, "ndcg10", 0.8));
        body.put("thresholds", exam.thresholds().stream().map(t -> Map.of("metric", t.metric(), "min", t.bound(), "value", 0.9, "met", true)).toList());
        body.put("leakage", Map.of("questions", n, "answeredForBlindReader", List.of()));
        body.put("search", Map.of("embedding", "in-server", "model", "multilingual-e5-small", "questions", n, "byMeaning", n));
        body.put("failures", List.of());
        if (edit != null) {
            edit.accept(body);
        }
        ExamReport r = ExamReport.of(body);
        SigningKey key = SigningKey.generate();
        Files.writeString(e.resolve("report.json"), r.canonical(), StandardCharsets.UTF_8);
        Files.writeString(e.resolve("report.sig.json"), JSON.writeValueAsString(ExamReport.signatureFile(r, r.sign(key), key.publicKeys())), StandardCharsets.UTF_8);
        return e;
    }

    /** One surefire report; {@code outcomes} gives a method's child element ({@code <failure/>}, {@code <skipped/>}), or "" when it passed. */
    void surefire(String suite, Map<String, String> outcomes) throws Exception {
        Path s = dir.resolve("out/search");
        Files.createDirectories(s);
        StringBuilder cases = new StringBuilder();
        outcomes.forEach((m, child) -> cases.append("<testcase name=\"").append(m).append("\">").append(child).append("</testcase>"));
        Files.writeString(s.resolve("TEST-com.ash.suci.x." + suite + ".xml"), "<?xml version=\"1.0\"?><testsuite name=\"com.ash.suci.x." + suite + "\" tests=\""
                + outcomes.size() + "\" failures=\"" + outcomes.values().stream().filter(c -> c.startsWith("<failure")).count() + "\" errors=\"0\" skipped=\""
                + outcomes.values().stream().filter(c -> c.startsWith("<skipped")).count() + "\">" + cases + "</testsuite>");
    }

    static Map<String, String> passed(String... methods) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String x : methods) {
            m.put(x, "");
        }
        return m;
    }

    static final Map<String, List<String>> SUITES = Map.of(
            "SearchGateServerTest", List.of("theIndexRouteFindsWhatTheExactRouteFinds", "eightSearchesAtOnceAnswerAsOneAlone"),
            "SearchRoutesLeakageTest", List.of("aCarvedReaderNeverReachesAnIndexRoute", "hiddenPlantsChangeNeitherTheAnswerNorTheTimeOfAnyRoute",
                    "everyRouteReadsByIndexUnderTheGuard", "theProbeSeesAPlantedLeak"),
            "LeakageV6SearchTest", List.of("hiddenPlantsChangeNeitherTheAnswerNorTheTimeOfAnyRoute", "passagesPastTheirWindowAreAnsweredByNoRoute"),
            "SearchLimitsTest", List.of("theProductionProfileRefusesGinFirstWordsAndDevelopmentAllowsIt",
                    "wordsAreSkippedOverFourHundredThousandPassagesByTheScopesSizeAlone", "aCarvedScopeIsRefusedOnePassagePastTwoMillionAndNotAtIt"),
            "AsOfReplayTest", List.of("asOfReplaysEveryPast"));

    void searchTests() throws Exception {
        for (var e : SUITES.entrySet()) {
            surefire(e.getKey(), passed(e.getValue().toArray(String[]::new)));
        }
    }

    /** A suite with one method changed. */
    void surefire(String suite, String method, String child) throws Exception {
        Map<String, String> m = passed(SUITES.get(suite).toArray(String[]::new));
        m.put(method, child);
        surefire(suite, m);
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

    static final String NO_SCOPE = "org.opentest4j.TestAbortedException: Assumption failed: this store gives no Shelf scope";

    /** A kit suite with two shelf cases and one other; {@code skip} gives the child of the case of that index (0 and 1 are the shelf cases). */
    void kitSuite(String suite, Map<Integer, String> skip) throws Exception {
        List<String> names = List.of("throughAShelfTheSameAnswerAsJenaOverItsMembers(String, String)[1]",
                "throughAShelfTheSameAnswerAsJenaOverItsMembers(String, String)[2]", "sameAnswerAsJena(String, String)[1]");
        StringBuilder cases = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            cases.append("<testcase name=\"").append(names.get(i)).append("\">").append(skip.getOrDefault(i, "")).append("</testcase>");
        }
        Files.writeString(dir.resolve("out/conformance/TEST-com.ash.suci.x." + suite + ".xml"), "<?xml version=\"1.0\"?><testsuite name=\"com.ash.suci.x."
                + suite + "\" tests=\"" + names.size() + "\" failures=\"0\" errors=\"0\" skipped=\"" + skip.size() + "\">" + cases + "</testsuite>");
    }

    static String skipped(String why) {
        return "<skipped type=\"org.opentest4j.TestAbortedException\"><![CDATA[" + why + "\n\tat x.Kit.method(Kit.java:69)]]></skipped>";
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
        o.put("exam-evidence", dir.resolve("evidence").toString());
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
        exam(null);
        searchTests();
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
        assertEquals("deferred", r.item(5).path("figures").path("ksResidual").asText());
        assertEquals("deferred", r.item(4).path("figures").path("pullP95At50Subscribers").asText());
        for (String check : List.of("2a", "2b", "2c", "2d", "2e", "2f", "2g")) {
            assertEquals("PASS", r.item(2).path("figures").path("checks").path(check).path("status").asText(), check + r.item(2));
        }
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

    static String why(Ran r, String check) {
        assertEquals(1, r.code(), r.out());
        return r.item(2).path("figures").path("checks").path(check).path("status").asText() + " " + r.item(2).path("failures");
    }

    @Test
    void theSearchExamMustBeAPassedSignedRunByMeaningThatShowsTheBlindReaderNothing() throws Exception {
        green();
        exam(b -> {
            b.put("verdict", "FAILED");
            b.put("leakage", Map.of("questions", 56, "answeredForBlindReader", List.of("q-001")));
            b.put("search", Map.of("embedding", "in-server", "model", "none", "questions", 56, "byMeaning", 0));
        });
        String why = why(gate(Map.of()), "2a");
        assertTrue(why.startsWith("FAIL") && why.contains("did not pass") && why.contains("must see nothing") && why.contains("by meaning"), why);
        exam(b -> b.put("fixture", true));
        assertTrue(why(gate(Map.of()), "2a").contains("test fixture"));
        Path e = exam(null);
        Files.writeString(e.resolve("report.json"), Files.readString(e.resolve("report.json")).replace("0.8", "0.99"));
        assertTrue(why(gate(Map.of()), "2a").contains("does not verify"));
        Files.delete(e.resolve("report.json"));
        Ran r = gate(Map.of());
        assertTrue(why(r, "2a").startsWith("NOT_RUN"));
        assertEquals("NOT_RUN", r.item(2).path("status").asText());
    }

    @Test
    void lowRecallADifferentAnswerUnderLoadAndASkippedTestBlock() throws Exception {
        green();
        surefire("SearchGateServerTest", "theIndexRouteFindsWhatTheExactRouteFinds", "<failure message=\"recall 0.85\"/>");
        assertTrue(why(gate(Map.of()), "2b").startsWith("FAIL"));
        surefire("SearchGateServerTest", "theIndexRouteFindsWhatTheExactRouteFinds", "<skipped/>");
        Ran r = gate(Map.of());
        assertTrue(why(r, "2b").startsWith("NOT_RUN"));
        assertEquals("NOT_RUN", r.item(2).path("status").asText());
        searchTests();
        surefire("SearchGateServerTest", "eightSearchesAtOnceAnswerAsOneAlone", "<failure/>");
        assertTrue(why(gate(Map.of()), "2c").startsWith("FAIL"));
        Files.delete(dir.resolve("out/search/TEST-com.ash.suci.x.SearchGateServerTest.xml"));
        r = gate(Map.of());
        assertTrue(why(r, "2b").startsWith("NOT_RUN") && why(r, "2c").startsWith("NOT_RUN"), r.item(2).toString());
    }

    @Test
    void theLeakageGateOnTheSearchRoutesBlocksAndAnUnjudgedTimingIsWrittenIn() throws Exception {
        green();
        surefire("SearchRoutesLeakageTest", "everyRouteReadsByIndexUnderTheGuard", "<failure/>");
        assertTrue(why(gate(Map.of()), "2d").startsWith("FAIL"));
        Files.delete(dir.resolve("out/search/TEST-com.ash.suci.x.LeakageV6SearchTest.xml"));
        searchTests();
        Files.delete(dir.resolve("out/search/TEST-com.ash.suci.x.LeakageV6SearchTest.xml"));
        assertTrue(why(gate(Map.of()), "2d").startsWith("NOT_RUN"));
        searchTests();
        String skip = "<skipped message=\"not judged: shared machine\"/>";
        surefire("SearchRoutesLeakageTest", "hiddenPlantsChangeNeitherTheAnswerNorTheTimeOfAnyRoute", skip);
        surefire("LeakageV6SearchTest", "hiddenPlantsChangeNeitherTheAnswerNorTheTimeOfAnyRoute", skip);
        Ran r = gate(Map.of());
        assertEquals(0, r.code(), r.out());
        assertEquals("not judged: shared machine", r.item(2).path("figures").path("checks").path("2d").path("timing").asText());
        surefire("SearchRoutesLeakageTest", "theProbeSeesAPlantedLeak", skip);
        assertTrue(why(gate(Map.of()), "2d").startsWith("NOT_RUN"), "only the timed test may go unjudged");
    }

    @Test
    void asOfAndTheLimitsBlock() throws Exception {
        green();
        surefire("AsOfReplayTest", "asOfReplaysEveryPast", "<failure/>");
        assertTrue(why(gate(Map.of()), "2e").startsWith("FAIL"));
        searchTests();
        surefire("SearchLimitsTest", "aCarvedScopeIsRefusedOnePassagePastTwoMillionAndNotAtIt", "<skipped/>");
        assertTrue(why(gate(Map.of()), "2f").startsWith("NOT_RUN"));
    }

    @Test
    void aMissingDeferredLineOrAClaimedFigureBlocksAndTheRepositoryDocumentsDoNot() throws Exception {
        green();
        Files.writeString(dir.resolve("repo/docs/SIZING.md"), "\nSearch meets 200 ms p95 at 10M passages.\n", java.nio.file.StandardOpenOption.APPEND);
        String why = why(gate(Map.of()), "2g");
        assertTrue(why.startsWith("FAIL") && why.contains("docs/SIZING.md:9"), why);
        repo();
        Files.writeString(dir.resolve("repo/CHANGELOG.md"), "# Changelog\n\n## Release 2\n\n- Search.\n\n## Sprint 11\n\n" + LINES);
        assertTrue(why(gate(Map.of()), "2g").contains("A deferred line is missing from CHANGELOG.md"), "the lines belong to the Release 2 notes");
        repo();
        Files.delete(dir.resolve("repo/docs/LIMITS.md"));
        assertTrue(why(gate(Map.of()), "2g").startsWith("NOT_RUN"));
        DocsClaims.Result real = DocsClaims.check(Path.of("../.."));
        assertEquals(List.of(), real.claims(), "the repository's own documents claim nothing past the evidence");
        assertEquals(List.of(), real.missingLines());
        assertTrue(real.ok());
        for (String claim : List.of("Search answers in 200 ms p95 at any size.", "Search meets 200 ms p95 at 10k.", "200 ms p95 is shown at 10k only.",
                "Search answers in 200 ms p95 at 10,500 passages.", "Release 2 searches in 80 ms.", "Recall@10 is 0.96 in R2.",
                "As of, a search takes 2.5 s in R2.")) {
            assertTrue(DocsClaims.claims(claim), claim);
        }
        for (String fair : DocsClaims.DEFERRED) {
            assertFalse(DocsClaims.claims(fair), fair);
        }
        assertFalse(DocsClaims.claims("At 10M, 200 ms p95 is not shown."));
        assertFalse(DocsClaims.claims("At 10M (S11) fused p95 was 0.7 to 1.1 s."));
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
    void onlyTheShelfCasesOfTheStoreWithNoShelfScopeMayBeSkipped() throws Exception {
        green();
        for (String s : List.of("PgSparqlConformanceTest", "SparqlConformanceTest", "FusekiSparqlConformanceTest")) {
            kitSuite(s, Map.of());
        }
        kitSuite("ScopedReaderConformanceTest", Map.of(0, skipped(NO_SCOPE), 1, skipped(NO_SCOPE)));
        Ran r = gate(Map.of());
        assertEquals(0, r.code(), r.out());
        assertEquals("2 skipped by design, the same cases ran on PostgreSQL, the plugin and Fuseki", r.item(5).path("figures").path("skippedByDesign").asText());

        kitSuite("ScopedReaderConformanceTest", Map.of(0, skipped(NO_SCOPE), 1, skipped("Assumption failed: no server")));
        r = gate(Map.of());
        assertEquals("FAIL", r.item(5).path("status").asText());
        assertTrue(r.item(5).path("failures").toString().contains("another reason"), r.item(5).toString());

        kitSuite("ScopedReaderConformanceTest", Map.of(0, skipped(NO_SCOPE)));
        r = gate(Map.of());
        assertEquals("FAIL", r.item(5).path("status").asText());
        assertTrue(r.item(5).path("failures").toString().contains("not the same cases"), r.item(5).toString());

        kitSuite("ScopedReaderConformanceTest", Map.of(0, skipped(NO_SCOPE), 1, skipped(NO_SCOPE), 2, skipped(NO_SCOPE)));
        assertEquals("FAIL", gate(Map.of()).item(5).path("status").asText(), "a case that is not a shelf case");

        kitSuite("ScopedReaderConformanceTest", Map.of(0, skipped(NO_SCOPE), 1, skipped(NO_SCOPE)));
        kitSuite("FusekiSparqlConformanceTest", Map.of(0, skipped(NO_SCOPE)));
        r = gate(Map.of());
        assertEquals("FAIL", r.item(5).path("status").asText());
        assertTrue(r.item(5).path("failures").toString().contains("FusekiSparqlConformanceTest was not green"), r.item(5).toString());
    }

    @Test
    void aModelNotInReleaseTwoThatTheGateDidNotHoldFailsItemSix() throws Exception {
        green();
        parts(all -> all.get("models").put("held", List.of(Map.of("model", "phi", "refused", false))));
        Ran r = gate(Map.of());
        assertEquals("FAIL", r.item(6).path("status").asText());
        assertTrue(r.item(6).path("failures").toString().contains("did not hold it"), r.item(6).toString());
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
