// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.gate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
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

    /** The classes held to 200 ms p95 (§6 item 2): the reader of every Library and carved scopes up to about 30,000 passages. */
    public static final List<String> HELD = List.of("whole", "0.1%", "30k");
    /** How LIMITS may name a held class that misses: any of these beside its figure. */
    static final Map<String, List<String>> LABELS = Map.of("whole", List.of("whole", "reader of every Library"), "0.1%", List.of("0.1%"), "30k",
            List.of("30k", "30,000"));
    public static final double P95_MS = 200, AS_OF_P95_MS = 3000, RECALL = 0.9, LATE = 0.001;
    public static final long FEED_POSITIONS = 1_000_000L, SEARCH_PASSAGES = 10_000L;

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

    /**
     * Search at 10k, from the bench's figures ({@code search-bench-1m.json}) and its verdict ({@code .verdict}: QUIET, or SHARED, which passes
     * and is written into the item, with the late-lane share then recorded only; anything else fails), and the claim rule over the documents.
     */
    public static Item search(Path benchDir, Path repo) throws IOException {
        Builder b = new Builder(2, "Search at 10k passages: 200 ms p95 or named in LIMITS, recall@10, late lanes, leakage gate, as of; no claim past the measured scale (10k)");
        Path f = benchDir == null ? null : benchDir.resolve("search-bench-1m.json");
        if (f == null || !Files.isRegularFile(f)) {
            return b.notRun("There is no search-bench-1m.json in " + benchDir + ": run suci-eval/bin/search-bench-1m.sh first.");
        }
        b.put("figures", f.toString());
        Path vf = benchDir.resolve("search-bench-1m.json.verdict");
        String verdict = Files.isRegularFile(vf) ? Files.readString(vf, StandardCharsets.UTF_8).strip() : "MISSING";
        b.put("machine", verdict);
        boolean shared = verdict.startsWith("SHARED");
        if (shared) {
            b.put("note", "measured on a shared machine, 10k passages");
        } else if (!verdict.startsWith("QUIET")) {
            b.fail("The 10k run has no usable machine verdict (" + verdict + "), so it must be repeated.");
        }
        JsonNode stage = null;
        for (JsonNode s : read(f).path("stages")) {
            if (s.path("passages").asLong() == SEARCH_PASSAGES) {
                stage = s;
            }
        }
        if (stage == null) {
            return b.notRun("The bench figures hold no stage of 10,000 passages.");
        }
        String limits = text(repo.resolve("docs/LIMITS.md"));
        JsonNode now = stage.path("now").path("8 clients");
        if (now.isMissingNode()) {
            b.fail("The bench did not measure with 8 concurrent searches.");
        }
        Map<String, Object> held = new TreeMap<>();
        long late = 0, searches = 0;
        for (String cls : HELD) {
            JsonNode cell = now.path(cls).path("fused");
            if (!cell.has("p95Ms")) {
                b.fail("The class " + cls + " was not measured end to end (fused).");
                continue;
            }
            double p95 = cell.path("p95Ms").asDouble();
            Map<String, Object> m = new TreeMap<>();
            m.put("fusedP95Ms", p95);
            if (p95 >= P95_MS) {
                boolean named = namedInLimits(limits, cls, p95);
                m.put("namedInLimits", named);
                if (!named) {
                    b.fail("The class " + cls + " has a fused p95 of " + Math.round(p95) + " ms and LIMITS does not name it with that figure.");
                }
            }
            for (String mode : List.of("words", "meaning", "fused")) {
                JsonNode c = now.path(cls).path(mode);
                if (c.has("n")) {
                    searches += c.path("n").asLong();
                    late += c.path("searchesWithALateLane").asLong();
                }
            }
            held.put(cls, m);
        }
        b.put("heldTo200ms", held);
        Map<String, Object> beyond = new TreeMap<>();
        now.fields().forEachRemaining(e -> {
            if (!HELD.contains(e.getKey()) && e.getValue().path("fused").has("p95Ms")) {
                beyond.put(e.getKey(), e.getValue().path("fused").path("p95Ms").asDouble());
            }
        });
        b.put("statedLimitsFusedP95Ms", beyond);
        double lateShare = searches == 0 ? 1 : (double) late / searches;
        b.put("lateLane", Map.of("searches", searches, "withALateLane", late, "share", lateShare));
        if (searches == 0 || (!shared && lateShare >= LATE)) {
            b.fail("Searches with a late lane in the classes held to 200 ms were " + late + " of " + searches + ", not fewer than 1 in 1,000.");
        }
        recall(b, stage);
        int probes = 0;
        List<String> leaks = new ArrayList<>();
        for (var it = stage.path("leakage").fields(); it.hasNext();) {
            var e = it.next();
            if (e.getValue().has("verdict")) {
                probes++;
                if (!"pass".equals(e.getValue().path("verdict").asText())) {
                    leaks.add(e.getKey() + ": " + e.getValue().path("verdict").asText());
                }
            }
        }
        b.put("leakageGate", Map.of("probes", probes, "findings", leaks));
        if (probes == 0) {
            b.fail("The leakage gate did not run on the 10k database.");
        }
        leaks.forEach(l -> b.fail("Leakage finding at 10k, which blocks the tag: " + l + "."));
        JsonNode cap = stage.path("asOf").path("cap");
        int docs = cap.path("documents").asInt(0);
        Map<String, Double> byDocs = new TreeMap<>();
        cap.path("fusedP95ByDocuments").fields().forEachRemaining(e -> byDocs.put(e.getKey(), e.getValue().asDouble()));
        b.put("asOf", Map.of("capDocuments", docs, "fusedP95MsByDocuments", byDocs));
        if (docs <= 0) {
            b.fail("No as-of cap was set: no document count had a fused p95 under 3 s.");
        }
        byDocs.forEach((d, p) -> {
            if (Integer.parseInt(d) <= docs && p >= AS_OF_P95_MS) {
                b.fail("As of " + d + " documents, within the cap of " + docs + ", the fused p95 is " + Math.round(p) + " ms, not under 3 s.");
            }
        });
        if (stage.has("queryEmbedding")) {
            b.put("queryEmbedding", stage.path("queryEmbedding").isObject() ? stage.path("queryEmbedding").path("p95Ms").asDouble() : stage.path("queryEmbedding").asText());
        }
        DocsClaims.Result docsCheck = DocsClaims.check(repo);
        List<String> claims = docsCheck.claims().stream().map(c -> c.file() + ":" + c.line() + ": " + c.sentence()).toList();
        b.put("documents", Map.of("claimsPast10k", claims, "limitsStates200msAt10kOnly", docsCheck.limitsStatesIt(), "missing", docsCheck.missingFiles()));
        claims.forEach(c -> b.fail("A document claims past the measured scale (200 ms p95 is shown at 10k only): " + c));
        if (!docsCheck.limitsStatesIt()) {
            b.fail("LIMITS does not state that 200 ms p95 is shown at 10k only.");
        }
        docsCheck.missingFiles().forEach(m -> b.fail("The document " + m + " is missing."));
        return b.done();
    }

    /** recall@10 on real embeddings, every class that takes a meaning route: the exact route at its full re-rank, the index route at the chosen ef_search. */
    private static void recall(Builder b, JsonNode stage) {
        JsonNode r = stage.path("recallAt10");
        int ef = stage.path("settingsFromThisRun").path("suci.search.ef-search").asInt(200);
        Map<String, Object> by = new TreeMap<>();
        double least = Double.MAX_VALUE;
        for (var it = r.fields(); it.hasNext();) {
            var e = it.next();
            JsonNode c = e.getValue();
            if (!c.isObject() || "refused".equals(c.path("route").asText())) {
                continue;
            }
            double v;
            if ("exact".equals(c.path("route").asText())) {
                v = -1;
                for (var f = c.fields(); f.hasNext();) {
                    var x = f.next();
                    if (x.getKey().startsWith("rerank")) {
                        v = Math.max(v, x.getValue().asDouble());
                    }
                }
            } else {
                v = c.path("ef" + ef).asDouble(-1);
            }
            by.put(e.getKey(), v);
            least = Math.min(least, v);
        }
        String vectors = r.path("vectors").asText("");
        b.put("recallAt10", Map.of("byClass", by, "efSearch", ef, "vectors", vectors));
        if (by.isEmpty()) {
            b.fail("recall@10 was not measured.");
        } else if (least < RECALL) {
            b.fail("recall@10 is " + least + " in at least one class, under 0.9.");
        }
        if (!vectors.startsWith("real")) {
            b.fail("recall@10 was measured on " + (vectors.isBlank() ? "unknown" : vectors) + " vectors, not real embeddings.");
        }
    }

    /** Whether a line of LIMITS names the class (by any of its labels) and its p95 as whole milliseconds ("312 ms") or seconds ("0.31 s"). */
    static boolean namedInLimits(String limits, String cls, double p95) {
        String ms = Math.round(p95) + " ms", s = String.format(Locale.ROOT, "%.1f s", p95 / 1000), s2 = String.format(Locale.ROOT, "%.2f s", p95 / 1000);
        for (String line : limits.split("\n")) {
            boolean label = LABELS.getOrDefault(cls, List.of(cls)).stream().anyMatch(line::contains);
            if (label && (line.contains(ms) || (p95 >= 1000 && (line.contains(s) || line.contains(s2))))) {
                return true;
            }
        }
        return false;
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
        Builder b = new Builder(5, "Conformance kit and leakage green on PostgreSQL and the external store; K-S recorded");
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
        for (String need : CONFORMANCE) {
            Map<String, Integer> s = suites.get(need);
            if (s == null || s.get("tests") == 0) {
                b.fail("The suite " + need + " did not run.");
            } else if (s.get("failures") + s.get("errors") + s.get("skipped") > 0) {
                b.fail("The suite " + need + " was not green: " + s.get("failures") + " failed, " + s.get("errors") + " in error, " + s.get("skipped") + " skipped.");
            }
        }
        Path lf = leakageDir == null ? null : leakageDir.resolve("leakage-v6.json");
        if (lf == null || !Files.isRegularFile(lf)) {
            b.fail("There is no leakage v6 result, so the external store's leakage and its K-S figures are not known.");
            return b.done();
        }
        JsonNode l = read(lf);
        JsonNode store = l.path("families").path("store");
        b.put("leakageStore", Map.of("probes", store.path("probes").asInt(), "findings", store.path("findings").asInt(), "controlFired",
                store.path("controlFired").asBoolean()));
        if (store.path("probes").asInt() == 0 || !store.path("controlFired").asBoolean() || store.path("findings").asInt() + store.path("errors").asInt() > 0) {
            b.fail("Leakage on the external store is not green in leakage v6.");
        }
        List<Object> ks = new ArrayList<>();
        for (String k : List.of("residuals", "measurements")) {
            for (JsonNode x : l.path(k)) {
                if ("store".equals(x.path("family").asText())) {
                    ks.add(Map.of("name", x.path("name").asText(), "detail", x.path("detail").asText(), "figures", JSON.convertValue(x.path("figures"), Map.class)));
                }
            }
        }
        b.put("ksResiduals", ks);
        if (ks.isEmpty()) {
            b.fail("The external store's K-S result was not recorded in leakage v6.");
        }
        return b.done();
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
