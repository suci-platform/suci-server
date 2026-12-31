// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.gate;

import com.ash.suci.eval.exam.Corpus;
import com.ash.suci.eval.exam.Exam;
import com.ash.suci.eval.exam.ExamReport;
import com.ash.suci.llm.Hashes;
import com.ash.suci.trust.sign.SigningKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;

/**
 * The checks of the R2 gate (S12 contract §6), one per item, each from the files a step left: pure reading, so each is tested on small
 * fixtures. Every item is blocking: the tag needs all seven. A file that is not there makes its item NOT_RUN, which blocks like a failure.
 */
public final class GateChecks {

    /** One item of §6: its status (PASS, FAIL or NOT_RUN), the figures it was judged on, and why it failed (one sentence each). */
    public record Item(int number, String name, String status, Map<String, Object> figures, List<String> failures) {
        public boolean passed() {
            return status.equals("PASS");
        }

        public Map<String, Object> body() {
            Map<String, Object> m = new TreeMap<>();
            m.put("number", number);
            m.put("name", name);
            m.put("blocking", true);
            m.put("status", status);
            m.put("figures", figures);
            m.put("failures", failures);
            return m;
        }
    }

    static final ObjectMapper JSON = new ObjectMapper();

    public static final double RECALL = 0.9;
    public static final long FEED_POSITIONS = 1_000_000L;

    private GateChecks() {
    }

    static final class Builder {
        final int number;
        final String name;
        final Map<String, Object> figures = new LinkedHashMap<>();
        final List<String> failures = new ArrayList<>();

        Builder(int number, String name) {
            this.number = number;
            this.name = name;
        }

        Builder fail(String sentence) {
            failures.add(sentence);
            return this;
        }

        Builder put(String k, Object v) {
            figures.put(k, v);
            return this;
        }

        Item done() {
            return new Item(number, name, failures.isEmpty() ? "PASS" : "FAIL", figures, List.copyOf(failures));
        }

        Item notRun(String sentence) {
            return new Item(number, name, "NOT_RUN", figures, List.of(sentence));
        }
    }

    static JsonNode read(Path f) throws IOException {
        return JSON.readTree(Files.readString(f, StandardCharsets.UTF_8));
    }

    /** A part's schema must be the repository's full schema file: the fresh database was built from it. */
    static void schema(Builder b, JsonNode part, String schemaSha256) {
        String got = part.path("schemaSha256").asText("");
        b.put("schemaSha256", got);
        if (schemaSha256 != null && !schemaSha256.equals(got)) {
            b.fail("The fresh database was built from a schema other than db/suci-schema.sql (" + abbreviate(got) + " against " + abbreviate(schemaSha256) + ").");
        }
    }

    private static String abbreviate(String sha) {
        return sha == null || sha.length() < 12 ? String.valueOf(sha) : sha.substring(0, 12);
    }

    // ------------------------------------------------------------------------------------------------------------------------------ item 1

    public static Item leakage(Path dir) throws IOException {
        Builder b = new Builder(1, "Leakage v6: 0 findings, and every family's planted-leak control fires");
        Path f = dir == null ? null : dir.resolve("leakage-v6.json");
        if (f == null || !Files.isRegularFile(f)) {
            return b.notRun("There is no leakage-v6.json in " + dir + ".");
        }
        JsonNode n = read(f);
        b.put("result", f.toString()).put("pass", n.path("pass").asBoolean(false)).put("findingCount", n.path("findingCount").asInt(-1))
                .put("errorCount", n.path("errorCount").asInt(-1));
        Map<String, Object> fams = new TreeMap<>();
        n.path("families").fields().forEachRemaining(e -> fams.put(e.getKey(), Map.of("probes", e.getValue().path("probes").asInt(),
                "controlFired", e.getValue().path("controlFired").asBoolean())));
        b.put("families", fams);
        if (!n.path("pass").asBoolean(false)) {
            b.fail("Leakage v6 did not pass: " + n.path("findingCount").asInt() + " findings, " + n.path("errorCount").asInt() + " probes that did not run, "
                    + "missing families " + n.path("missingFamilies") + ", families whose control never fired " + n.path("familiesWithoutAControl") + ".");
            for (JsonNode x : n.path("findings")) {
                b.fail("Leakage finding: " + x.path("family").asText() + " " + x.path("probe").asText() + ": " + x.path("detail").asText() + ".");
            }
        }
        return b.done();
    }

    // ------------------------------------------------------------------------------------------------------------------------------ item 2

    /** One surefire test case: {@code status} is passed, failed or skipped; {@code message} is the skip's reason. */
    private record Case(String status, String message) {
    }

    /** One surefire suite: its counts and its cases by method name. */
    private record Suite(int tests, int failed, int skipped, Map<String, Case> cases) {
    }

    /** One check of item 2: NOT_RUN until something says otherwise is wrong, FAIL when anything did. */
    private static final class Check {
        final Map<String, Object> figures = new LinkedHashMap<>();
        final List<String> failures = new ArrayList<>(), missing = new ArrayList<>();

        String status() {
            return !failures.isEmpty() ? "FAIL" : !missing.isEmpty() ? "NOT_RUN" : "PASS";
        }
    }

    static final String SEARCH_EXAM = "search-scenarios", NOT_JUDGED = "not judged: shared machine";
    private static final String GATE_TEST = "SearchGateServerTest", ROUTES = "SearchRoutesLeakageTest", ROUTES_V6 = "LeakageV6SearchTest",
            LIMITS_TEST = "SearchLimitsTest", AS_OF_TEST = "AsOfReplayTest";
    private static final String HIDDEN_PLANTS = "hiddenPlantsChangeNeitherTheAnswerNorTheTimeOfAnyRoute";

    /**
     * Search, with no bench (S12 contract, "R2 gate without benches"): 2a the signed search exam on in-server embeddings, 2b to 2f test reports
     * (surefire XML in {@code tests}), 2g the claim rule over the documents. A missing file is NOT_RUN and blocks like a failure.
     */
    public static Item search(Path examDir, Path tests, Path repo) throws IOException {
        Builder b = new Builder(2, "Search: recall by exam and by the index route, 8 searches at once, the leakage gate, as of, the limits; no claim past the evidence");
        Map<String, Suite> suites = suites(tests);
        Map<String, Check> checks = new LinkedHashMap<>();
        checks.put("2a", recallByExam(examDir));
        checks.put("2b", cases(suites, GATE_TEST, "theIndexRouteFindsWhatTheExactRouteFinds"));
        checks.put("2c", cases(suites, GATE_TEST, "eightSearchesAtOnceAnswerAsOneAlone"));
        checks.put("2d", leakageGate(suites));
        Check asOf = new Check();
        green(asOf, suites, LIMITS_TEST);
        green(asOf, suites, AS_OF_TEST);
        checks.put("2e", asOf);
        Check limits = cases(suites, LIMITS_TEST, "theProductionProfileRefusesGinFirstWordsAndDevelopmentAllowsIt",
                "wordsAreSkippedOverFourHundredThousandPassagesByTheScopesSizeAlone", "aCarvedScopeIsRefusedOnePassagePastTwoMillionAndNotAtIt");
        green(limits, suites, LIMITS_TEST);
        checks.put("2f", limits);
        checks.put("2g", claims(repo));

        Map<String, Object> by = new TreeMap<>();
        List<String> missing = new ArrayList<>();
        checks.forEach((id, c) -> {
            Map<String, Object> m = new TreeMap<>(c.figures);
            m.put("status", c.status());
            by.put(id, m);
            c.failures.forEach(f -> b.fail(id + ": " + f));
            c.missing.forEach(f -> missing.add(id + ": " + f));
        });
        b.put("checks", by);
        if (b.failures.isEmpty() && !missing.isEmpty()) {
            return new Item(b.number, b.name, "NOT_RUN", b.figures, List.copyOf(missing));
        }
        missing.forEach(b::fail);
        return b.done();
    }

    private static Map<String, Suite> suites(Path dir) throws IOException {
        Map<String, Suite> out = new TreeMap<>();
        if (dir == null || !Files.isDirectory(dir)) {
            return out;
        }
        try (var files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.getFileName().toString().startsWith("TEST-") && p.toString().endsWith(".xml")).sorted().toList()) {
                Element e = xml(f);
                String name = e.getAttribute("name");
                Map<String, Case> cases = new TreeMap<>();
                var list = e.getElementsByTagName("testcase");
                for (int i = 0; i < list.getLength(); i++) {
                    Element c = (Element) list.item(i);
                    String method = c.getAttribute("name").replaceFirst("\\(.*$", "");
                    Element skip = (Element) c.getElementsByTagName("skipped").item(0);
                    boolean bad = c.getElementsByTagName("failure").getLength() + c.getElementsByTagName("error").getLength() > 0;
                    cases.put(method, bad ? new Case("failed", "") : skip != null ? new Case("skipped", skip.getAttribute("message")) : new Case("passed", ""));
                }
                out.put(name.substring(name.lastIndexOf('.') + 1),
                        new Suite(num(e, "tests"), num(e, "failures") + num(e, "errors"), num(e, "skipped"), cases));
            }
        }
        return out;
    }

    /** The named test methods of a suite: each must have run and passed. */
    private static Check cases(Map<String, Suite> suites, String suite, String... methods) {
        Check c = new Check();
        for (String method : methods) {
            oneCase(c, suites, suite, method);
        }
        return c;
    }

    private static void oneCase(Check c, Map<String, Suite> suites, String suite, String method) {
        Suite s = suites.get(suite);
        Case got = s == null ? null : s.cases().get(method);
        String name = suite + "#" + method;
        c.figures.put(name, got == null ? "no result" : got.status());
        if (got == null) {
            c.missing.add("The test " + name + " left no result.");
        } else if (got.status().equals("failed")) {
            c.failures.add("The test " + name + " failed.");
        } else if (got.status().equals("skipped")) {
            c.missing.add("The test " + name + " was skipped.");
        }
    }

    /** A whole suite: it ran, nothing failed, nothing was skipped. */
    private static void green(Check c, Map<String, Suite> suites, String suite) {
        Suite s = suites.get(suite);
        if (s == null || s.tests() == 0) {
            c.figures.put(suite, "no result");
            c.missing.add("The suite " + suite + " left no result.");
            return;
        }
        c.figures.put(suite, s.tests() + " tests, " + s.failed() + " failed, " + s.skipped() + " skipped");
        if (s.failed() > 0) {
            c.failures.add("The suite " + suite + " had " + s.failed() + " tests failed or in error.");
        } else if (s.skipped() > 0) {
            c.missing.add("The suite " + suite + " skipped " + s.skipped() + " tests.");
        }
    }

    /** 2d: the four tests of the search routes and the leakage v6 search suite; a timing half skipped as not judged is written so. */
    private static Check leakageGate(Map<String, Suite> suites) {
        Check c = new Check();
        for (String method : List.of("aCarvedReaderNeverReachesAnIndexRoute", HIDDEN_PLANTS, "everyRouteReadsByIndexUnderTheGuard", "theProbeSeesAPlantedLeak")) {
            Suite s = suites.get(ROUTES);
            Case got = s == null ? null : s.cases().get(method);
            if (method.equals(HIDDEN_PLANTS) && notJudged(got)) {
                c.figures.put(ROUTES + "#" + method, "skipped");
                c.figures.put("timing", NOT_JUDGED);
                continue;
            }
            oneCase(c, suites, ROUTES, method);
        }
        Suite v6 = suites.get(ROUTES_V6);
        if (v6 != null && v6.failed() == 0 && v6.skipped() == 1 && notJudged(v6.cases().get(HIDDEN_PLANTS))) {
            c.figures.put(ROUTES_V6, v6.tests() + " tests, 0 failed, 1 skipped");
            c.figures.put("timing", NOT_JUDGED);
        } else {
            green(c, suites, ROUTES_V6);
        }
        return c;
    }

    private static boolean notJudged(Case c) {
        return c != null && c.status().equals("skipped") && c.message().contains(NOT_JUDGED);
    }

    /**
     * 2a: the signed report of the search exam among the exam evidence: PASSED with its thresholds met, on this build's exam and corpus, every
     * question searched by meaning with in-server embeddings, and nothing answered for the reader who must see nothing.
     */
    private static Check recallByExam(Path dir) throws IOException {
        Check c = new Check();
        List<Path> reports = new ArrayList<>();
        if (dir != null && Files.isDirectory(dir)) {
            try (var all = Files.walk(dir)) {
                for (Path p : all.filter(p -> p.getFileName().toString().equals("report.json")).sorted().toList()) {
                    if (SEARCH_EXAM.equals(read(p).path("exam").path("id").asText())) {
                        reports.add(p);
                    }
                }
            }
        }
        if (reports.isEmpty()) {
            c.missing.add("There is no signed report of the " + SEARCH_EXAM + " exam" + (dir == null ? " (--exam-evidence)." : " in " + dir + "."));
            return c;
        }
        Corpus.Source source = Corpus.Source.classpath();
        Exam exam = Exam.load(source, SEARCH_EXAM);
        String corpus = Corpus.open(source, exam.corpusLock()).sha256();
        List<String> why = List.of();
        for (Path p : reports) {
            Map<String, Object> figures = new LinkedHashMap<>();
            why = examReport(p, exam, corpus, figures);
            c.figures.clear();
            c.figures.putAll(figures);
            if (why.isEmpty()) {
                return c;
            }
        }
        c.failures.addAll(why);
        return c;
    }

    private static List<String> examReport(Path p, Exam exam, String corpusSha256, Map<String, Object> figures) throws IOException {
        List<String> why = new ArrayList<>();
        String canonical = Files.readString(p, StandardCharsets.UTF_8);
        JsonNode r = JSON.readTree(canonical);
        figures.put("report", p.toString());
        figures.put("reportSha256", Hashes.sha256(canonical));
        Path sf = p.resolveSibling("report.sig.json");
        boolean verified = false;
        if (Files.isRegularFile(sf)) {
            JsonNode sig = read(sf);
            try {
                Base64.Decoder b64 = Base64.getDecoder();
                SigningKey.PublicKeys keys = new SigningKey.PublicKeys(sig.path("keyId").asText(), b64.decode(sig.path("mlDsaPublic").asText()),
                        b64.decode(sig.path("ed25519Public").asText()));
                verified = SigningKey.keyIdOf(keys.mlDsa(), keys.ed25519()).equals(keys.keyId())
                        && ExamReport.verify(keys, canonical, b64.decode(sig.path("signature").asText()));
                figures.put("keyId", keys.keyId());
            } catch (IllegalArgumentException e) {
                verified = false;
            }
        }
        figures.put("verified", verified);
        if (!verified) {
            why.add("The signature of the search exam report does not verify.");
        }
        figures.put("verdict", r.path("verdict").asText());
        if (r.path("fixture").asBoolean(false)) {
            why.add("The search exam report is a test fixture, not a real run.");
        }
        if (!"PASSED".equals(r.path("verdict").asText())) {
            why.add("The search exam did not pass.");
        }
        if (!exam.sha256().equals(r.path("exam").path("sha256").asText()) || !corpusSha256.equals(r.path("corpus").path("sha256").asText())) {
            why.add("The search exam report is not of this build's exam and corpus.");
        }
        figures.put("scores", JSON.convertValue(r.path("scores"), Map.class));
        Set<String> met = new TreeSet<>();
        for (JsonNode t : r.path("thresholds")) {
            if (t.path("met").asBoolean(false)) {
                met.add(t.path("metric").asText());
            }
        }
        for (Exam.Threshold t : exam.thresholds()) {
            if (!met.contains(t.metric())) {
                why.add("The search exam threshold " + t.metric() + " is not met.");
            }
        }
        JsonNode blind = r.path("leakage").path("answeredForBlindReader");
        int questions = exam.searchItems().size();
        if (!blind.isArray() || !blind.isEmpty() || r.path("leakage").path("questions").asInt() != questions) {
            why.add("The reader who must see nothing was not asked all " + questions + " questions without a hit.");
        }
        JsonNode s = r.path("search");
        figures.put("search", JSON.convertValue(s.isMissingNode() ? JSON.createObjectNode() : s, Map.class));
        if (!"in-server".equals(s.path("embedding").asText()) || s.path("questions").asInt() != questions || s.path("byMeaning").asInt() != questions) {
            why.add("The search exam was not run with every question searched by meaning on in-server embeddings.");
        }
        return why;
    }

    /** 2g: the documents carry the deferred lines and claim no search figure measured in R2. */
    private static Check claims(Path repo) throws IOException {
        Check c = new Check();
        DocsClaims.Result r = DocsClaims.check(repo);
        List<String> found = r.claims().stream().map(x -> x.file() + ":" + x.line() + ": " + x.sentence()).toList();
        c.figures.put("claims", found);
        c.figures.put("missingDeferredLines", r.missingLines());
        c.figures.put("missingFiles", r.missingFiles());
        found.forEach(x -> c.failures.add("A document claims past the evidence: " + x));
        r.missingLines().forEach(x -> c.failures.add("A deferred line is missing from " + x));
        r.missingFiles().forEach(x -> c.missing.add("The document " + x + " is missing."));
        return c;
    }

    private static String text(Path f) throws IOException {
        return Files.isRegularFile(f) ? Files.readString(f, StandardCharsets.UTF_8) : "";
    }

    // ------------------------------------------------------------------------------------------------------------------------------ item 3

    public static Item determinism(Path part, String schemaSha256) throws IOException {
        Builder b = new Builder(3, "Tier 1 and Tier 2 bit-identical across two runs and two worker counts");
        if (part == null || !Files.isRegularFile(part)) {
            return b.notRun("The determinism step left no part (determinism.json).");
        }
        JsonNode n = read(part);
        schema(b, n, schemaSha256);
        for (String tier : List.of("tier1", "tier2")) {
            JsonNode t = n.path(tier);
            if (t.has("notRun")) {
                b.put(tier, Map.of("notRun", t.path("notRun").asText()));
                b.fail(tier.equals("tier1") ? "Tier 1 was not run: " + t.path("notRun").asText() : "Tier 2 was not run: " + t.path("notRun").asText());
                continue;
            }
            List<Object> runs = new ArrayList<>();
            java.util.Set<String> hashes = new java.util.TreeSet<>(), workers = new java.util.TreeSet<>();
            for (JsonNode r : t.path("runs")) {
                runs.add(Map.of("workers", r.path("workers").asInt(), "outputSha256", r.path("outputSha256").asText()));
                hashes.add(r.path("outputSha256").asText());
                workers.add(r.path("workers").asText());
            }
            b.put(tier, Map.of("exam", t.path("exam").asText(), "runs", runs));
            if (runs.size() < 2 || workers.size() < 2) {
                b.fail("Tier " + tier.substring(4) + " ran " + runs.size() + " times on " + workers.size() + " worker counts, not at least two of each.");
            } else if (hashes.size() != 1) {
                b.fail("Tier " + tier.substring(4) + " output was not bit-identical across runs and worker counts.");
            }
        }
        return b.done();
    }

    // ------------------------------------------------------------------------------------------------------------------------------ item 4

    public static Item feed(Path part, String schemaSha256, long minPositions) throws IOException {
        Builder b = new Builder(4, "Feed: no lost event over 1M positions with out-of-order commits; replay gives duplicates only; a long transaction is waited for");
        if (part == null || !Files.isRegularFile(part)) {
            return b.notRun("The feed step left no part (feed.json).");
        }
        JsonNode n = read(part);
        schema(b, n, schemaSha256);
        long positions = n.path("positions").asLong();
        JsonNode s = n.path("straight"), r = n.path("resume"), l = n.path("longTransaction");
        b.put("pullP95At50Subscribers", "deferred");
        b.put("positions", positions).put("committedEvents", n.path("committedEvents").asLong()).put("rolledBackPositions", n.path("rolledBackPositions").asLong())
                .put("outOfOrderCommits", n.path("outOfOrderCommits").asLong()).put("seconds", n.path("seconds").asDouble());
        b.put("straight", JSON.convertValue(s, Map.class)).put("resume", JSON.convertValue(r, Map.class)).put("longTransaction", JSON.convertValue(l, Map.class));
        if (positions < minPositions) {
            b.fail("The feed was checked over " + positions + " positions, not " + minPositions + ".");
        }
        if (n.path("outOfOrderCommits").asLong() <= 0) {
            b.fail("No commit came out of position order, so the check proved nothing.");
        }
        if (s.path("lost").asLong(-1) != 0 || s.path("duplicates").asLong(-1) != 0 || s.path("unknown").asLong(-1) != 0) {
            b.fail("A straight read of the feed lost " + s.path("lost").asLong() + " events, repeated " + s.path("duplicates").asLong() + " and told "
                    + s.path("unknown").asLong() + " that were never committed.");
        }
        if (r.path("kills").asLong() < 1) {
            b.fail("The reader was never killed and resumed.");
        }
        if (r.path("lost").asLong(-1) != 0 || r.path("notDuplicates").asLong(-1) != 0 || r.path("unknown").asLong(-1) != 0) {
            b.fail("Kill and resume lost " + r.path("lost").asLong() + " events and told " + (r.path("notDuplicates").asLong() + r.path("unknown").asLong())
                    + " that were not duplicates of what it had.");
        }
        if (!l.path("waited").asBoolean(false) || l.path("told").asLong() != 1) {
            b.fail("The long transaction was not waited for: the feed passed its position while it ran, or told its event " + l.path("told").asLong() + " times.");
        }
        return b.done();
    }

    // ------------------------------------------------------------------------------------------------------------------------------ item 5

    /** The suites item 5 needs: the conformance kits on PostgreSQL and the external store (the plugin and Fuseki), and leakage on both. */
    public static final List<String> CONFORMANCE = List.of("PgSparqlConformanceTest", "PgPathConformanceTest", "SparqlConformanceTest",
            "SparqlPathConformanceTest", "FusekiSparqlConformanceTest", "FusekiPathConformanceTest", "ScopeRewriterConformanceTest",
            "ScopedReaderConformanceTest", "SparqlLeakageTest", "FusekiLeakageTest", "GraphLeakageServerTest");

    public static Item conformance(Path surefire, Path leakageDir) throws IOException {
        Builder b = new Builder(5, "Conformance kit and leakage green on PostgreSQL and the external store; the store's K-S figure deferred");
        if (surefire == null || !Files.isDirectory(surefire)) {
            return b.notRun("The conformance step left no test reports in " + surefire + ".");
        }
        Map<String, Map<String, Integer>> suites = new TreeMap<>();
        try (var files = Files.list(surefire)) {
            for (Path f : files.filter(p -> p.getFileName().toString().startsWith("TEST-") && p.toString().endsWith(".xml")).sorted().toList()) {
                Element e = xml(f);
                String name = e.getAttribute("name");
                suites.put(name.substring(name.lastIndexOf('.') + 1), Map.of("tests", num(e, "tests"), "failures", num(e, "failures"), "errors", num(e, "errors"),
                        "skipped", num(e, "skipped")));
            }
        }
        b.put("suites", suites);
        if (suites.getOrDefault(NO_SHELF_STORE, Map.of()).getOrDefault("skipped", 0) > 0) {
            shelfSkips(b, surefire, suites.get(NO_SHELF_STORE).get("skipped"));
        }
        for (String need : CONFORMANCE) {
            Map<String, Integer> s = suites.get(need);
            if (s == null || s.get("tests") == 0) {
                b.fail("The suite " + need + " did not run.");
            } else if (s.get("failures") + s.get("errors") > 0 || (s.get("skipped") > 0 && !need.equals(NO_SHELF_STORE))) {
                b.fail("The suite " + need + " was not green: " + s.get("failures") + " failed, " + s.get("errors") + " in error, " + s.get("skipped") + " skipped.");
            }
        }
        Path lf = leakageDir == null ? null : leakageDir.resolve("leakage-v6.json");
        if (lf == null || !Files.isRegularFile(lf)) {
            b.fail("There is no leakage v6 result, so the external store's leakage is not known.");
            return b.done();
        }
        JsonNode l = read(lf);
        JsonNode store = l.path("families").path("store");
        b.put("leakageStore", Map.of("probes", store.path("probes").asInt(), "findings", store.path("findings").asInt(), "controlFired",
                store.path("controlFired").asBoolean()));
        if (store.path("probes").asInt() == 0 || !store.path("controlFired").asBoolean() || store.path("findings").asInt() + store.path("errors").asInt() > 0) {
            b.fail("Leakage on the external store is not green in leakage v6.");
        }
        b.put("ksResidual", "deferred");
        return b.done();
    }

    /** The one suite that may skip, on the one store that gives no Shelf scope, and only its shelf cases (Fable's ruling, r2-gate/4). */
    private static final String NO_SHELF_STORE = "ScopedReaderConformanceTest";
    /** The kit's suites on the stores that give a Shelf scope: the shelf cases skipped above must all have run here, in the same run. */
    private static final List<String> SHELF_STORES = List.of("PgSparqlConformanceTest", "SparqlConformanceTest", "FusekiSparqlConformanceTest");
    private static final String SHELF_CASE = "throughAShelfTheSameAnswerAsJenaOverItsMembers(";
    private static final String NO_SHELF_SCOPE = "this store gives no Shelf scope";

    /** Passes only when what was skipped is exactly the shelf cases, each for the one reason, and each ran on every store with a Shelf scope. */
    private static void shelfSkips(Builder b, Path surefire, int skipped) throws IOException {
        Map<String, String> own = testCases(surefire, NO_SHELF_STORE);
        Set<String> skippedCases = new TreeSet<>();
        for (var c : own.entrySet()) {
            if (c.getValue() == null) {
                continue;
            }
            skippedCases.add(c.getKey());
            String first = c.getValue().strip().lines().findFirst().orElse("");
            if (!c.getKey().startsWith(SHELF_CASE) || !first.endsWith(NO_SHELF_SCOPE)) {
                b.fail("The suite " + NO_SHELF_STORE + " skipped " + c.getKey() + " for another reason than a shelf case on a store with no Shelf scope: \""
                        + first + "\".");
                return;
            }
        }
        for (String other : SHELF_STORES) {
            Map<String, String> ran = testCases(surefire, other);
            Set<String> shelf = new TreeSet<>(ran.keySet());
            shelf.removeIf(n -> !n.startsWith(SHELF_CASE));
            if (ran.values().stream().anyMatch(v -> v != null)) {
                b.fail("The suite " + NO_SHELF_STORE + " may skip its shelf cases only when " + other + " runs them: it skipped tests.");
                return;
            }
            if (skipped != skippedCases.size() || !shelf.equals(skippedCases)) {
                b.fail("The suite " + NO_SHELF_STORE + " skipped " + skipped + " tests, and " + other + " ran " + shelf.size() + " shelf cases: not the same cases.");
                return;
            }
        }
        b.put("skippedByDesign", skipped + " skipped by design, the same cases ran on PostgreSQL, the plugin and Fuseki");
    }

    /** A suite's test cases by name: null for one that ran, else the skip's message. Empty when the suite left no report. */
    private static Map<String, String> testCases(Path surefire, String suite) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (var files = Files.list(surefire)) {
            for (Path f : files.filter(p -> p.getFileName().toString().startsWith("TEST-") && p.getFileName().toString().endsWith("." + suite + ".xml"))
                    .toList()) {
                var cases = xml(f).getElementsByTagName("testcase");
                for (int i = 0; i < cases.getLength(); i++) {
                    Element c = (Element) cases.item(i);
                    var skip = c.getElementsByTagName("skipped");
                    String why = null;
                    if (skip.getLength() > 0) {
                        Element s = (Element) skip.item(0);
                        why = s.getAttribute("message").isBlank() ? s.getTextContent() : s.getAttribute("message");
                    }
                    out.put(c.getAttribute("name"), why);
                }
            }
        }
        return out;
    }

    private static Element xml(Path f) throws IOException {
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setExpandEntityReferences(false);
            return dbf.newDocumentBuilder().parse(f.toFile()).getDocumentElement();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("The test report " + f + " is not XML.", e);
        }
    }

    private static int num(Element e, String attr) {
        String v = e.getAttribute(attr);
        return v.isBlank() ? 0 : (int) Double.parseDouble(v);
    }

    // ------------------------------------------------------------------------------------------------------------------------------ item 6

    public static Item models(Path part, String schemaSha256) throws IOException {
        Builder b = new Builder(6, "Every model in use has an APPROVED card matching models.lock, with a signed exam report; a swap without a card is refused");
        if (part == null || !Files.isRegularFile(part)) {
            return b.notRun("The model step left no part (models.json).");
        }
        JsonNode n = read(part);
        schema(b, n, schemaSha256);
        List<Object> models = new ArrayList<>();
        for (JsonNode m : n.path("models")) {
            models.add(JSON.convertValue(m, Map.class));
            String name = m.path("model").asText();
            if (!m.path("card").asBoolean()) {
                b.fail("The model " + name + " is in use and has no model card.");
                continue;
            }
            if (!m.path("hashMatches").asBoolean()) {
                b.fail("The card of " + name + " does not name the files models.lock and pieces.json pin: " + m.path("mismatch").asText("") + ".");
            }
            JsonNode ex = m.path("exam");
            if (!ex.path("verified").asBoolean() || !"PASSED".equals(ex.path("verdict").asText())) {
                b.fail("The card of " + name + " has no PASSED exam report whose signature verifies" + (ex.has("why") ? ": " + ex.path("why").asText() : "."));
            } else if (ex.path("fixture").asBoolean()) {
                b.fail("The exam report of " + name + " is a test fixture, not a real run.");
            }
            if (!m.path("approved").asBoolean() || !m.path("gateOpen").asBoolean()) {
                b.fail("The card of " + name + " did not become APPROVED with the model gate open for its hash.");
            }
        }
        b.put("models", models);
        List<Object> held = new ArrayList<>();
        for (JsonNode h : n.path("held")) {
            held.add(JSON.convertValue(h, Map.class));
            if (!h.path("refused").asBoolean()) {
                b.fail("The model " + h.path("model").asText() + " is not in Release 2 and the model gate did not hold it.");
            }
        }
        b.put("held", held);
        b.put("swap", JSON.convertValue(n.path("swap"), Map.class));
        if (models.isEmpty()) {
            b.fail("No model in use was found.");
        }
        if (!n.path("swap").path("refused").asBoolean()) {
            b.fail("A model swap without a card was not refused.");
        }
        return b.done();
    }

    // ------------------------------------------------------------------------------------------------------------------------------ item 7

    /** The builds item 7 names, by their option. */
    public static final Map<String, String> BUILDS = new LinkedHashMap<>();

    static {
        BUILDS.put("maven-verify", "Full Maven verify");
        BUILDS.put("console-pytest", "Console pytest (suci-ui)");
        BUILDS.put("ml-pytest", "suci-ml pytest");
        BUILDS.put("testdata-pytest", "suci-testdata pytest");
    }

    /**
     * The builds (each an exit code, a file holding one, or a JUnit XML report), the Release 2 notes, and what the test runs left behind.
     */
    public static Item builds(Map<String, String> results, Path repo, CleanupCheck.Result cleanup) throws IOException {
        Builder b = new Builder(7, "Full Maven verify, console, suci-ml and suci-testdata pytest green; CHANGELOG (Release 2); test databases, buckets and volumes removed");
        Map<String, Object> got = new TreeMap<>();
        for (var e : BUILDS.entrySet()) {
            String v = results.get(e.getKey());
            if (v == null || v.isBlank()) {
                got.put(e.getKey(), "not given");
                b.fail(e.getValue() + ": no result was given (--" + e.getKey() + ").");
                continue;
            }
            String verdict = buildResult(v);
            got.put(e.getKey(), verdict);
            if (!verdict.startsWith("green")) {
                b.fail(e.getValue() + " was not green: " + verdict + ".");
            }
        }
        b.put("builds", got);
        String changelog = text(repo.resolve("CHANGELOG.md"));
        boolean release2 = Pattern.compile("(?m)^#{1,3} .*Release 2\\b").matcher(changelog).find();
        b.put("changelogRelease2", release2);
        if (!release2) {
            b.fail("CHANGELOG.md has no Release 2 section.");
        }
        b.put("leftBehind", cleanup.left());
        b.put("cleanupNotes", cleanup.notes());
        b.put("lockedBuckets", cleanup.locked());
        cleanup.left().forEach((where, names) -> {
            if (!names.isEmpty()) {
                b.fail("Test runs left " + names.size() + " " + where + ": " + String.join(", ", names.subList(0, Math.min(5, names.size())))
                        + (names.size() > 5 ? " and " + (names.size() - 5) + " more" : "") + ".");
            }
        });
        cleanup.notChecked().forEach(b::fail);
        return b.done();
    }

    private static final Pattern INT = Pattern.compile("^\\s*(-?\\d+)\\b");

    /** "green (...)" or why not: an exit code, a file with an exit code, or a JUnit XML report. */
    static String buildResult(String v) throws IOException {
        Matcher m = INT.matcher(v);
        if (m.find() && !Files.exists(Path.of(v))) {
            int code = Integer.parseInt(m.group(1));
            return code == 0 ? "green (exit 0)" : "exit " + code;
        }
        Path f = Path.of(v);
        if (!Files.isRegularFile(f)) {
            return "no such file " + v;
        }
        String text = Files.readString(f, StandardCharsets.UTF_8).strip();
        if (text.startsWith("<")) {
            Element e = xml(f);
            int tests = 0, bad = 0, skipped = 0;
            List<Element> suites = new ArrayList<>();
            if (e.getTagName().equals("testsuite")) {
                suites.add(e);
            } else {
                var list = e.getElementsByTagName("testsuite");
                for (int i = 0; i < list.getLength(); i++) {
                    suites.add((Element) list.item(i));
                }
            }
            for (Element s : suites) {
                tests += num(s, "tests");
                bad += num(s, "failures") + num(s, "errors");
                skipped += num(s, "skipped");
            }
            return tests > 0 && bad == 0 ? "green (" + tests + " tests, " + skipped + " skipped, " + f.getFileName() + ")"
                    : tests + " tests, " + bad + " failed or in error (" + f.getFileName() + ")";
        }
        Matcher c = INT.matcher(text);
        if (!c.find()) {
            return "the file " + v + " holds no exit code";
        }
        int code = Integer.parseInt(c.group(1));
        return code == 0 ? "green (exit 0, " + f.getFileName() + ")" : "exit " + code + " (" + f.getFileName() + ")";
    }
}
