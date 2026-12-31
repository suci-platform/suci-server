// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.gate;

import com.ash.suci.eval.exam.ExamReport;
import com.ash.suci.eval.exam.ExamRunner;
import com.ash.suci.llm.Hashes;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.trust.sign.SigningKey;
import com.ash.suci.trust.sign.SigningKeyFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The R3 gate's report (S18 contract §7), beside {@link R2Gate}: it reads what the final test's eight steps left and writes the gate report as a
 * signed Library Exam report ({@code report.json}, {@code report.md}, {@code report.sig.json}), rules string {@value #RULES_ID}.
 *
 * <p>Each step writes one evidence file, {@code <evidence>/item-<n>.json}: {@code {"pass": true|false, "commit": "<sha>", "figures": {...},
 * "failures": ["one sentence", ...]}}. A file that is not there is NOT_RUN and blocks. Every item must name the same commit, the tag's. Item 2 also
 * needs every leakage verdict file of v5 to v12 the step names, each PASS (the timing verdict as §5 left it: PASS or SHARED, written into the
 * item). <strong>No item reads a bench folder</strong>: an evidence path under a folder named {@code bench} is refused.
 *
 * <p>Foundation (S18 §0) gives the signatures and the plain reading; the gate lane (s18-gate) adds each item's own checks.
 *
 * <pre>
 *   R3Gate --out DIR --repo DIR --evidence DIR --commit SHA [--key-file FILE]
 * </pre>
 *
 * <p>Hardened by the S18 review (B4): {@code --commit} is required and must be {@code git rev-parse HEAD} of {@code --repo} on a clean tree;
 * {@code item-2.json} names, for each leakage verdict file, its SHA-256 and the commit of its run ({@code figures.verdicts.<file>.sha256},
 * {@code .commit}), and for a SHARED one its {@code attempts} (3) and the LIMITS line of each undecided probe ({@code .limits}), each found in
 * {@code docs/LIMITS.md}; only the versions with timing probes ({@link #TIMED}) may be SHARED; item 5 needs twelve stops passed on Linux and on
 * Windows ({@code figures.linux.stops}, {@code .passed}); item 2 is NOT_RUN while the repository holds no leakage v11 or v12.
 *
 * Exit status: 0 every item passed, 1 an item failed or did not run, 2 the report could not be written.
 */
public final class R3Gate {

    static final String RULES_ID = "r3-gate/1";
    /** What the gate holds a release to, hashed into the report as the exam's own SHA-256: a change to a rule is a new gate. */
    static final String RULES = RULES_ID + ": S18 contract section 7: one final test on one commit from a fresh database built from the full schema file; "
            + "eight items, every one blocking; a missing file is NOT_RUN; no item reads a bench folder; every timed figure deferred";

    /** The eight items of the R3 final test, in order. */
    public static final List<String> ITEMS = List.of(
            "Full Maven verify on Linux and on Windows; console pytest; suci-ml and suci-testdata pytest",
            "Leakage v5 to v12 in one run: 0 findings, every family's control fired; the timing verdict as the quiet run left it",
            "The Library Exam for every model card in use, each report signed; Tier 1 and Tier 2 bit-identical across two runs and across Linux and Windows",
            "Every correctness case of the S13 to S17 contracts by its test class; the kill-and-resume cases at their full counts",
            "A fresh install on Linux and on Windows with no setting: pilot install, seed, check; the twelve stops pass on both",
            "SIGTERM during embedding on the real model, 50 times, no crash file",
            "DocsClaims over LIMITS, SIZING, WINDOWS and the Release 3 notes: every bench line deferred, no figure claimed",
            "CHANGELOG (Release 3) and the traceability workbook updated; test databases, buckets, folders and children removed");

    /** The leakage verdict files item 2 needs, each one word. */
    public static final List<String> LEAKAGE_VERDICTS = List.of("leakage-v5.verdict", "leakage-v6.verdict", "leakage-v7.verdict", "leakage-v8.verdict",
            "leakage-v9.verdict", "leakage-v10.verdict", "leakage-v11.verdict", "leakage-v12.verdict");

    /** The leakage versions with timing probes: only their verdicts may be SHARED (S18 review B4). v12 holds v11's timing family. */
    public static final List<String> TIMED = List.of("leakage-v7.verdict", "leakage-v8.verdict", "leakage-v9.verdict", "leakage-v10.verdict",
            "leakage-v11.verdict", "leakage-v12.verdict");

    /** The attempts a SHARED verdict needs before it may stand (S18 contract §7: three attempts on three nights). */
    public static final int SHARED_ATTEMPTS = 3;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PrintStream out, err;

    R3Gate(PrintStream out, PrintStream err) {
        this.out = out;
        this.err = err;
    }

    public static void main(String[] args) {
        System.exit(new R3Gate(System.out, System.err).run(args));
    }

    int run(String[] args) {
        try {
            return gate(R2Gate.options(args));
        } catch (IllegalArgumentException | IllegalStateException e) {
            err.println(e.getMessage());
            return 2;
        } catch (Exception e) {
            err.println("The gate report could not be written: " + e.getMessage());
            return 2;
        }
    }

    private int gate(Map<String, String> o) throws Exception {
        Path dir = path(o, "out"), repo = path(o, "repo"), evidence = path(o, "evidence");
        if (dir == null || repo == null || evidence == null || o.get("commit") == null || o.get("commit").isBlank()) {
            throw new IllegalArgumentException("The options --out, --repo, --evidence and --commit are required.");
        }
        refuseBench(evidence);
        requireHead(repo, o.get("commit"));
        Files.createDirectories(dir);
        Instant started = Instant.now();
        Path schemaFile = repo.resolve("db/suci-schema.sql");
        String schemaSha = Files.isRegularFile(schemaFile) ? Hashes.sha256(Files.readAllBytes(schemaFile)) : null;
        List<GateChecks.Item> items = items(evidence, o.get("commit"), repo);
        boolean passed = items.stream().allMatch(GateChecks.Item::passed);
        Map<String, Object> body = body(items, passed, o, schemaSha, started, inputs(evidence));
        String canonical = Hashes.canonical(body);
        ExamReport report = new ExamReport(canonical, Hashes.sha256(canonical), markdown(body, items));
        SigningKey key = SigningKeyFile.loadOrCreate(path(o, "key-file") != null ? path(o, "key-file") : dir.resolve("gate-signing.key"));
        ExamReport.Signed s = report.sign(key);
        Files.writeString(dir.resolve("report.json"), report.canonical(), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("report.md"), report.markdown(), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("report.sig.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(ExamReport.signatureFile(report, s,
                key.publicKeys())), StandardCharsets.UTF_8);
        for (GateChecks.Item i : items) {
            out.println("item " + i.number() + ": " + i.status() + "  " + i.name());
            i.failures().forEach(f -> out.println("    " + f));
        }
        out.println(passed ? "PASSED" : "FAILED");
        return passed ? 0 : 1;
    }

    /**
     * The commit must be the repository's HEAD on a clean tree (S18 review B4): evidence for a tag is evidence for the code as checked out.
     */
    static void requireHead(Path repo, String commit) throws IOException, InterruptedException {
        String head = git(repo, "rev-parse", "HEAD").strip();
        if (!head.equals(commit.strip())) {
            throw new IllegalStateException("The commit " + commit + " is not the repository's HEAD (" + head + "), so the gate does not judge it.");
        }
        if (!git(repo, "status", "--porcelain").isBlank()) {
            throw new IllegalStateException("The repository has changes that are not committed, so the gate does not judge it.");
        }
    }

    private static String git(Path repo, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("git", "-C", repo.toString()));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String text = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) {
            throw new IllegalStateException("The repository " + repo + " could not be read with git.");
        }
        return text;
    }

    /** The eight items judged from the evidence folder; {@code commit} is the one every item must name; {@code repo} holds docs/LIMITS.md. */
    static List<GateChecks.Item> items(Path evidence, String commit, Path repo) throws IOException {
        refuseBench(evidence);
        List<GateChecks.Item> items = new ArrayList<>();
        for (int n = 1; n <= ITEMS.size(); n++) {
            items.add(n == 2 ? leakage(evidence, commit, repo) : n == 5 ? pilot(evidence, commit) : item(evidence, n, commit));
        }
        return items;
    }

    /** Item 5: twelve stops, every one PASS, on Linux and on Windows (S18 review B4). */
    static GateChecks.Item pilot(Path evidence, String commit) throws IOException {
        GateChecks.Item base = item(evidence, 5, commit);
        if (base.status().equals("NOT_RUN")) {
            return base;
        }
        GateChecks.Builder b = new GateChecks.Builder(5, ITEMS.get(4));
        base.figures().forEach(b::put);
        base.failures().forEach(b::fail);
        JsonNode figures = GateChecks.read(evidence.resolve("item-5.json")).path("figures");
        for (String os : List.of("linux", "windows")) {
            JsonNode f = figures.path(os);
            if (f.path("stops").asInt(-1) != 12 || f.path("passed").asInt(-1) != 12) {
                b.fail("The tour on " + os + " did not pass all twelve stops (stops " + f.path("stops").asText("none") + ", passed "
                        + f.path("passed").asText("none") + ").");
            }
        }
        return b.done();
    }

    /** One item read from {@code item-<n>.json}: NOT_RUN when absent, FAIL when it says so or names another commit, else PASS. */
    static GateChecks.Item item(Path evidence, int n, String commit) throws IOException {
        GateChecks.Builder b = new GateChecks.Builder(n, ITEMS.get(n - 1));
        Path f = evidence.resolve("item-" + n + ".json");
        if (!Files.isRegularFile(f)) {
            return b.notRun("The step left no " + f.getFileName() + ", so the item did not run.");
        }
        JsonNode j = GateChecks.read(f);
        j.path("figures").properties().forEach(e -> b.put(e.getKey(), JSON.convertValue(e.getValue(), Object.class)));
        String named = j.path("commit").asText("");
        b.put("commit", named);
        if (commit != null && !commit.isBlank() && !commit.equals(named)) {
            b.fail("The step ran on commit " + (named.isEmpty() ? "(none named)" : named) + ", not on the tag's commit " + commit + ".");
        }
        j.path("failures").forEach(x -> b.fail(x.asText()));
        if (!j.path("pass").asBoolean(false) && b.failures.isEmpty()) {
            b.fail("The step reports that it did not pass.");
        }
        return b.done();
    }

    /** Item 2: its own file, and the one-word verdict of every leakage version beside it; v7's timing may be SHARED under ruling 4 of S18. */
    static GateChecks.Item leakage(Path evidence, String commit, Path repo) throws IOException {
        GateChecks.Item base = item(evidence, 2, commit);
        if (base.status().equals("NOT_RUN")) {
            return base;
        }
        Path bin = repo.resolve("java/suci-eval/bin");
        if (!Files.isRegularFile(bin.resolve("leakage-v11.sh")) || !Files.isRegularFile(bin.resolve("leakage-v12.sh"))) {
            return new GateChecks.Builder(2, ITEMS.get(1)).notRun("Leakage v11 and v12 are not in this repository yet, so the item cannot run.");
        }
        JsonNode stated = GateChecks.read(evidence.resolve("item-2.json")).path("figures").path("verdicts");
        Path limitsFile = repo.resolve("docs/LIMITS.md");
        String limits = Files.isRegularFile(limitsFile) ? Files.readString(limitsFile, StandardCharsets.UTF_8) : "";
        GateChecks.Builder b = new GateChecks.Builder(2, ITEMS.get(1));
        base.figures().forEach(b::put);
        base.failures().forEach(b::fail);
        Map<String, String> verdicts = new TreeMap<>();
        List<String> missing = new ArrayList<>();
        for (String v : LEAKAGE_VERDICTS) {
            Path f = evidence.resolve("leakage").resolve(v);
            if (!Files.isRegularFile(f)) {
                missing.add(v);
                continue;
            }
            byte[] bytes = Files.readAllBytes(f);
            String word = new String(bytes, StandardCharsets.UTF_8).strip().toUpperCase(Locale.ROOT);
            verdicts.put(v, word);
            JsonNode s = stated.path(v);
            if (!Hashes.sha256(bytes).equals(s.path("sha256").asText(""))) {
                b.fail(v + " is not the file item-2.json names by its SHA-256.");
            }
            if (!s.path("commit").asText("").equals(commit)) {
                b.fail(v + " was written by a run on commit " + s.path("commit").asText("(none named)") + ", not on " + commit + ".");
            }
            if (word.equals("SHARED")) {
                if (!TIMED.contains(v)) {
                    b.fail(v + " says SHARED, and that version has no timing probe that could refuse to judge.");
                }
                if (s.path("attempts").asInt(0) != SHARED_ATTEMPTS) {
                    b.fail(v + " is SHARED after " + s.path("attempts").asInt(0) + " attempts, not " + SHARED_ATTEMPTS + ".");
                }
                if (s.path("limits").isEmpty()) {
                    b.fail(v + " is SHARED and item-2.json names no LIMITS line for its undecided probes.");
                }
                for (JsonNode tag : s.path("limits")) {
                    if (!limits.contains(tag.asText())) {
                        b.fail(v + " names the LIMITS line " + tag.asText() + ", and docs/LIMITS.md does not hold it.");
                    }
                }
            } else if (!word.equals("PASS")) {
                b.fail(v + " says " + word + ".");
            }
        }
        b.put("verdicts", verdicts);
        if (!missing.isEmpty()) {
            return b.notRun("No verdict file for " + String.join(", ", missing) + ".");
        }
        if (verdicts.containsValue("SHARED")) {
            b.put("timing", "SHARED: every undecided probe has its own LIMITS line, and the debt stands before any bank's own documents or people");
        }
        return b.done();
    }

    /** No item reads a bench folder (S18 §7): the evidence must not live under one. */
    static void refuseBench(Path evidence) {
        for (Path part : evidence.toAbsolutePath().normalize()) {
            String name = part.toString().toLowerCase(Locale.ROOT);
            if (name.equals("bench") || name.endsWith("-bench") || name.startsWith("bench-")) {
                throw new IllegalArgumentException("The evidence folder " + evidence + " is a bench folder, and no item of the R3 gate reads one.");
            }
        }
    }

    private static Path path(Map<String, String> o, String k) {
        String v = o.get(k);
        return v == null || v.isBlank() ? null : Path.of(v);
    }

    private static Map<String, Object> inputs(Path evidence) throws IOException {
        Map<String, Object> m = new TreeMap<>();
        if (Files.isDirectory(evidence)) {
            try (var w = Files.walk(evidence)) {
                for (Path p : w.filter(Files::isRegularFile).sorted().toList()) {
                    m.put(evidence.relativize(p).toString().replace('\\', '/'), Hashes.sha256(Files.readAllBytes(p)));
                }
            }
        }
        return m;
    }

    private static Map<String, Object> body(List<GateChecks.Item> items, boolean passed, Map<String, String> o, String schemaSha, Instant started,
            Map<String, Object> inputs) {
        Map<String, Object> b = new TreeMap<>();
        b.put("format", ExamRunner.FORMAT);
        Map<String, Object> exam = new TreeMap<>();
        exam.put("id", "r3-gate");
        exam.put("version", "1");
        exam.put("kind", "R3_GATE");
        exam.put("title", "Release 3 gate (S18 contract section 7)");
        exam.put("sha256", Hashes.sha256(RULES));
        exam.put("rules", RULES);
        b.put("exam", exam);
        b.put("corpus", Map.of("sha256", Hashes.sha256(Hashes.canonical(inputs)), "files", inputs.size(), "inputs", inputs));
        b.put("subject", "Sūci Server" + (o.containsKey("commit") ? " at commit " + o.get("commit") : ""));
        Map<String, Object> schema = new TreeMap<>();
        schema.put("file", "db/suci-schema.sql");
        schema.put("sha256", schemaSha == null ? "missing" : schemaSha);
        schema.put("version", SchemaFile.VERSION);
        b.put("schema", schema);
        b.put("runId", "r3-gate-" + UUID.randomUUID());
        b.put("startedAt", started.toString());
        b.put("finishedAt", Instant.now().toString());
        List<Map<String, Object>> bodies = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        int ok = 0;
        for (GateChecks.Item i : items) {
            bodies.add(i.body());
            ok += i.passed() ? 1 : 0;
            i.failures().forEach(f -> failures.add("Item " + i.number() + ": " + f));
        }
        b.put("items", bodies);
        b.put("scores", Map.of("itemsPassed", ok, "itemsBlocking", items.size()));
        b.put("verdict", passed ? "PASSED" : "FAILED");
        b.put("failures", failures);
        return b;
    }

    @SuppressWarnings("unchecked")
    static String markdown(Map<String, Object> b, List<GateChecks.Item> items) {
        Map<String, Object> exam = (Map<String, Object>) b.get("exam"), schema = (Map<String, Object>) b.get("schema");
        StringBuilder s = new StringBuilder("# Library Exam report: r3-gate v1 (Release 3 gate)\n\n");
        s.append("**Verdict: ").append(b.get("verdict")).append("**\n\n");
        s.append("- Subject: ").append(b.get("subject")).append('\n');
        s.append("- Gate rules SHA-256: `").append(exam.get("sha256")).append("`\n");
        s.append("- Fresh databases from db/suci-schema.sql ").append(schema.get("version")).append(", SHA-256 `").append(schema.get("sha256")).append("`\n");
        s.append("- Every timed figure: deferred to the performance run after R3\n\n");
        s.append("| Item | Status | What |\n|---|---|---|\n");
        for (GateChecks.Item i : items) {
            s.append("| ").append(i.number()).append(" | ").append(i.passed() ? "PASS" : "**" + i.status() + "**").append(" | ").append(i.name()).append(" |\n");
        }
        for (GateChecks.Item i : items) {
            if (!i.failures().isEmpty()) {
                s.append("\n## ").append(i.number()).append(". ").append(i.name()).append("\n\n");
                i.failures().forEach(f -> s.append("- ").append(f).append('\n'));
            }
        }
        return s.toString();
    }

    /** For tests and callers that want the order: item numbers to names. */
    static Map<Integer, String> names() {
        Map<Integer, String> m = new LinkedHashMap<>();
        for (int i = 0; i < ITEMS.size(); i++) {
            m.put(i + 1, ITEMS.get(i));
        }
        return m;
    }
}
