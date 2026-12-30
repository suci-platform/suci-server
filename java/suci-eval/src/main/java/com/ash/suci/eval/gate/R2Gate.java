// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.gate;

import com.ash.suci.eval.exam.ExamReport;
import com.ash.suci.eval.exam.ExamRunner;
import com.ash.suci.llm.Hashes;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.trust.sign.SigningKey;
import com.ash.suci.trust.sign.SigningKeyFile;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The R2 gate's report (S12 contract §6: "One script runs these checks and writes the gate report as a signed Library Exam report: the first
 * one"). {@code suci-eval/bin/r2-gate.sh} runs the steps; this reads what they left, judges the seven items ({@link GateChecks}) and writes
 * {@code report.json} (canonical), {@code report.md} and {@code report.sig.json} into the output folder: an {@link ExamReport} signed with the
 * exam's purpose ({@value ExamReport#PURPOSE}), so {@code suci-eval exam verify --report report.json --signature report.sig.json} checks it.
 *
 * <pre>
 *   R2Gate --out DIR --repo DIR [--exam-evidence DIR] [--search-tests DIR] [--leakage-dir DIR] [--parts DIR] [--conformance DIR] [--key-file FILE] [--commit SHA]
 *          [--min-feed-positions 1000000] [--maven-verify X] [--console-pytest X] [--ml-pytest X] [--testdata-pytest X]
 *          [--db-urls URL,URL] [--db-user U] [--db-password P] [--s3-endpoint URL] [--s3-key K] [--s3-secret S] [--volumes FILE]
 * </pre>
 *
 * X is an exit code, a file holding one, or a JUnit XML report. Exit status: 0 every item passed, 1 an item failed or did not run, 2 the
 * report could not be written.
 */
public final class R2Gate {

    /** What the gate holds a release to, hashed into the report as the exam's own SHA-256: a change to a rule is a new gate. */
    static final String RULES = "r2-gate/4: S12 contract, \"R2 gate without benches\": no bench is read; search by the signed search exam on in-server "
            + "embeddings, recall@10 >= " + GateChecks.RECALL + " of the index route and 8 searches at once by test, the leakage gate, as of and the limits by "
            + "test, five deferred lines and no claim past the evidence; feed over " + GateChecks.FEED_POSITIONS + " positions; suites "
            + GateChecks.CONFORMANCE + " with no skip but the shelf cases of the store with no Shelf scope, run on the three stores with one; "
            + "models of models.lock carded, any other folder under models/ held; builds " + GateChecks.BUILDS.keySet() + "; timed figures deferred; every item blocking";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PrintStream out, err;

    R2Gate(PrintStream out, PrintStream err) {
        this.out = out;
        this.err = err;
    }

    public static void main(String[] args) {
        System.exit(new R2Gate(System.out, System.err).run(args));
    }

    int run(String[] args) {
        try {
            return gate(options(args));
        } catch (IllegalArgumentException | IllegalStateException e) {
            err.println(e.getMessage());
            return 2;
        } catch (Exception e) {
            err.println("The gate report could not be written: " + e.getMessage());
            return 2;
        }
    }

    static Map<String, String> options(String[] args) {
        Map<String, String> o = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("--")) {
                throw new IllegalArgumentException("The argument " + args[i] + " is not an option.");
            }
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException("The option " + args[i] + " needs a value.");
            }
            o.put(args[i].substring(2), args[++i]);
        }
        return o;
    }

    private static Path path(Map<String, String> o, String k) {
        String v = o.get(k);
        return v == null || v.isBlank() ? null : Path.of(v);
    }

    private int gate(Map<String, String> o) throws Exception {
        Path dir = path(o, "out");
        Path repo = path(o, "repo");
        if (dir == null || repo == null) {
            throw new IllegalArgumentException("The options --out and --repo are required.");
        }
        Files.createDirectories(dir);
        Instant started = Instant.now();
        Path schemaFile = repo.resolve("db/suci-schema.sql");
        String schemaSha = Files.isRegularFile(schemaFile) ? Hashes.sha256(Files.readAllBytes(schemaFile)) : null;
        Path parts = path(o, "parts") != null ? path(o, "parts") : dir.resolve("parts");
        Path leakage = path(o, "leakage-dir") != null ? path(o, "leakage-dir") : dir.resolve("leakage");
        Path conformance = path(o, "conformance") != null ? path(o, "conformance") : dir.resolve("conformance");
        Path searchTests = path(o, "search-tests") != null ? path(o, "search-tests") : dir.resolve("search");
        Path evidence = path(o, "exam-evidence");
        long minFeed = Long.parseLong(o.getOrDefault("min-feed-positions", String.valueOf(GateChecks.FEED_POSITIONS)));

        List<GateChecks.Item> items = new ArrayList<>();
        items.add(GateChecks.leakage(leakage));
        items.add(GateChecks.search(evidence, searchTests, repo));
        items.add(GateChecks.determinism(parts.resolve("determinism.json"), schemaSha));
        items.add(GateChecks.feed(parts.resolve("feed.json"), schemaSha, minFeed));
        items.add(GateChecks.conformance(conformance, leakage));
        items.add(GateChecks.models(parts.resolve("models.json"), schemaSha));
        Map<String, String> builds = new HashMap<>();
        GateChecks.BUILDS.keySet().forEach(k -> builds.put(k, o.get(k)));
        List<String> urls = o.containsKey("db-urls") ? List.of(o.get("db-urls").split(",")) : List.of();
        CleanupCheck.Result cleanup = CleanupCheck.check(urls, o.getOrDefault("db-user", "postgres"), o.getOrDefault("db-password", ""), o.get("s3-endpoint"),
                o.get("s3-key"), o.get("s3-secret"), path(o, "volumes"));
        items.add(GateChecks.builds(builds, repo, cleanup));

        boolean passed = items.stream().allMatch(GateChecks.Item::passed);
        Map<String, Object> body = body(items, passed, o, schemaSha, started, inputs(dir, leakage, evidence, searchTests, parts, conformance));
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
        out.println("Report: " + dir.resolve("report.md").toAbsolutePath() + " (signed by " + s.keyId() + ")");
        return passed ? 0 : 1;
    }

    /** Each input file the report was judged on, with its SHA-256, so the report names exactly what it read. */
    private static Map<String, Object> inputs(Path dir, Path leakage, Path evidence, Path searchTests, Path parts, Path conformance) throws IOException {
        Map<String, Object> m = new TreeMap<>();
        List<Path> files = new ArrayList<>();
        for (Path p : new Path[] {leakage.resolve("leakage-v6.json"), parts.resolve("determinism.json"), parts.resolve("feed.json"),
                parts.resolve("models.json")}) {
            files.add(p);
        }
        for (Path folder : new Path[] {conformance, searchTests}) {
            if (Files.isDirectory(folder)) {
                try (var l = Files.list(folder)) {
                    files.addAll(l.filter(p -> p.toString().endsWith(".xml")).sorted().toList());
                }
            }
        }
        if (evidence != null && Files.isDirectory(evidence)) {
            try (var l = Files.walk(evidence)) {
                files.addAll(l.filter(p -> p.getFileName().toString().matches("report(\\.sig)?\\.json")).sorted().toList());
            }
        }
        for (Path p : files) {
            if (Files.isRegularFile(p)) {
                Path rel = p.toAbsolutePath().startsWith(dir.toAbsolutePath()) ? dir.toAbsolutePath().relativize(p.toAbsolutePath()) : p.toAbsolutePath();
                m.put(rel.toString().replace('\\', '/'), Hashes.sha256(Files.readAllBytes(p)));
            }
        }
        return m;
    }

    private static Map<String, Object> body(List<GateChecks.Item> items, boolean passed, Map<String, String> o, String schemaSha, Instant started,
            Map<String, Object> inputs) {
        Map<String, Object> b = new TreeMap<>();
        b.put("format", ExamRunner.FORMAT);
        Map<String, Object> exam = new TreeMap<>();
        exam.put("id", "r2-gate");
        exam.put("version", "1");
        exam.put("kind", "R2_GATE");
        exam.put("title", "Release 2 gate (S12 contract section 6)");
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
        b.put("runId", "r2-gate-" + UUID.randomUUID());
        b.put("startedAt", started.toString());
        b.put("finishedAt", Instant.now().toString());
        List<Map<String, Object>> thresholds = new ArrayList<>(), bodies = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        int ok = 0;
        for (GateChecks.Item i : items) {
            bodies.add(i.body());
            Map<String, Object> t = new TreeMap<>();
            t.put("metric", "item " + i.number() + ": " + i.name());
            t.put("min", 1);
            t.put("value", i.passed() ? 1 : 0);
            t.put("met", i.passed());
            thresholds.add(t);
            ok += i.passed() ? 1 : 0;
            i.failures().forEach(f -> failures.add("Item " + i.number() + ": " + f));
        }
        b.put("items", bodies);
        b.put("thresholds", thresholds);
        b.put("scores", Map.of("itemsPassed", ok, "itemsBlocking", items.size()));
        b.put("verdict", passed ? "PASSED" : "FAILED");
        b.put("failures", failures);
        return b;
    }

    @SuppressWarnings("unchecked")
    static String markdown(Map<String, Object> b, List<GateChecks.Item> items) {
        Map<String, Object> exam = (Map<String, Object>) b.get("exam"), schema = (Map<String, Object>) b.get("schema");
        StringBuilder s = new StringBuilder("# Library Exam report: r2-gate v1 (Release 2 gate)\n\n");
        s.append("**Verdict: ").append(b.get("verdict")).append("**\n\n");
        s.append("- Subject: ").append(b.get("subject")).append('\n');
        s.append("- Gate rules SHA-256: `").append(exam.get("sha256")).append("`\n");
        s.append("- Inputs SHA-256: `").append(((Map<String, Object>) b.get("corpus")).get("sha256")).append("`\n");
        s.append("- Fresh databases from db/suci-schema.sql ").append(schema.get("version")).append(", SHA-256 `").append(schema.get("sha256")).append("`\n");
        s.append("- Run: ").append(b.get("runId")).append(", ").append(b.get("startedAt")).append(" to ").append(b.get("finishedAt")).append("\n\n");
        s.append("| Item | Status | What |\n|---|---|---|\n");
        for (GateChecks.Item i : items) {
            s.append("| ").append(i.number()).append(" | ").append(i.passed() ? "PASS" : "**" + i.status() + "**").append(" | ").append(i.name()).append(" |\n");
        }
        for (GateChecks.Item i : items) {
            s.append("\n## ").append(i.number()).append(". ").append(i.name()).append("\n\n");
            s.append("Status: ").append(i.status()).append("\n\n");
            i.figures().forEach((k, v) -> s.append("- ").append(k).append(": ").append(flat(v)).append('\n'));
            if (!i.failures().isEmpty()) {
                s.append("\nWhy not:\n\n");
                i.failures().forEach(f -> s.append("- ").append(f).append('\n'));
            }
        }
        return s.toString();
    }

    private static String flat(Object v) {
        try {
            return v instanceof String str ? str : JSON.writeValueAsString(v);
        } catch (IOException e) {
            return String.valueOf(v);
        }
    }

    /** For tests: the options as a list, in order. */
    static String[] args(Map<String, String> o) {
        List<String> a = new ArrayList<>();
        new LinkedHashMap<>(o).forEach((k, v) -> {
            a.add("--" + k);
            a.add(v);
        });
        return a.toArray(String[]::new);
    }
}
