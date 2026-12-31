// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.leakage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Leakage v7 (S13 contract §8 and §9 items 1 and 2): one run over Shelves, by the rule that a Shelf is a selector, never a grant. Each family's
 * probes run where their server runs (suci-app's {@code LeakageV7*} tests) and write a part here as JSON; the parts are joined into one
 * machine-readable result, {@code leakage-v7.json}, with a markdown beside it.
 *
 * <p>The families: {@code shelves} (per-reader membership, the one 404, no counts, rule text, preview, Study Tables, agents, as-of, shreds, rule
 * locality), {@code tierc} (a Shelf as the scope of graph, facts and search on PostgreSQL), {@code store} (the same on the external store,
 * through the {@code sparql} plugin's scoped reader), {@code language} (the bundled model's language hold) and {@code timing} (the seven timing
 * probes, kind {@code TIMING}).
 *
 * <p>A timing probe is judged as S11 ended (copied worlds, interleaved, the order-balanced paired shift two-sided within max(0.5 ms, 2%)), and
 * may also come back {@link Outcome#SHARED}: the machine was too loaded for its figures to decide either way, so the probe refused to judge.
 * The verdict is then {@code SHARED}, which does not pass: the run must be repeated on a quieter machine, as the 1M bench's is. A SHARED run
 * counts (it may close a sprint, by the S13 ruling; the quiet run is due before the pilot bank) only when nothing was found, every non-timing
 * probe is clean, every family's control fired, and the planted shift of twice the gate (S13 review item 3) was detected in the same run: if the planted shift went
 * undetected, the machine was too loaded to see even a known leak, and the run is {@code VOID}.
 *
 * <p>The result passes only when every family ran, no probe found anything, no probe failed to run or was refused a judgement, and each
 * family's planted-leak control fired. {@code java com.ash.suci.eval.leakage.LeakageV7 <dir>} joins the parts again, prints the summary and
 * exits 0 when it passes, 3 when it only shared the machine, 4 when it is void, 2 when nothing ran, 1 otherwise.
 *
 * <p>The verdict is also written alone, one word, to {@link #VERDICT}: {@code PASS}, {@code FAIL}, {@code SHARED}, {@code VOID} or {@code NOTRUN}.
 * The scripts and the sprint gate read that file and nothing else: the JSON holds other keys (each timing probe's own {@code probeVerdict})
 * that a text search would mistake for the run's.
 */
public final class LeakageV7 {

    /** The families a complete v7 run holds. */
    public static final List<String> FAMILIES = List.of("shelves", "tierc", "store", "language", "timing");

    /** The joined result's file name. */
    public static final String RESULT = "leakage-v7.json";

    /** The run's verdict alone, one word and a line end, written after the result and the markdown. */
    public static final String VERDICT = "leakage-v7.verdict";

    /** The kind of a probe: what it reads (answers, statuses, sentences) or how long it takes. */
    public enum Kind {
        LEAKAGE, TIMING
    }

    /** Where the parts and the result go: {@code suci.leakage.v7.dir}, else {@code SUCI_LEAKAGE_V7_DIR}, else {@code target/leakage-v7}. */
    public static Path dir() {
        String env = System.getenv("SUCI_LEAKAGE_V7_DIR");
        String prop = System.getProperty("suci.leakage.v7.dir");
        return Path.of(prop != null && !prop.isBlank() ? prop : env != null && !env.isBlank() ? env : "target/leakage-v7");
    }

    public enum Outcome {
        /** The probe found nothing. */
        CLEAN,
        /** The probe found what the caller may not know. */
        FINDING,
        /** The probe could not run: the run proves nothing until it does. */
        ERROR,
        /** A planted leak was found by the probe that must find it. */
        CONTROL_FIRED,
        /** A planted leak went unseen: the probes are blind. */
        CONTROL_SILENT,
        /** A timing probe whose figures the loaded machine left undecided: it refused to judge; repeat it on a quieter machine. */
        SHARED,
        /** The probe was not run. */
        SKIPPED
    }

    /**
     * One probe. {@code oneSided} marks a SHARED timing probe whose every measurement lay past the gate on the same side (S13 review item 5);
     * {@code twiceGate} marks the planted shift of twice the gate, the control a SHARED run needs found in the same run (item 3).
     */
    public record Probe(String family, Kind kind, String name, Outcome outcome, String detail, boolean oneSided, boolean twiceGate) {
        public Probe(String family, Kind kind, String name, Outcome outcome, String detail) {
            this(family, kind, name, outcome, detail, false, false);
        }
    }

    /** A residual the contract states, with its figures; also a measurement reported beside a gate (K-S beside the paired shift). */
    public record Residual(String family, String name, String detail, Map<String, Object> figures) {
    }

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private LeakageV7() {
    }

    /** Writes one part (a test class's probes) under its own name, so parts from several classes and runs never overwrite each other. */
    public static synchronized void writePart(Path dir, String part, List<Probe> probes, List<Residual> residuals, List<Residual> measurements) {
        ObjectNode n = JSON.createObjectNode().put("part", part).put("at", Instant.now().toString());
        ArrayNode ps = n.putArray("probes");
        for (Probe p : probes) {
            ps.addObject().put("family", p.family()).put("kind", p.kind().name()).put("name", p.name()).put("outcome", p.outcome().name())
                    .put("detail", p.detail()).put("oneSided", p.oneSided()).put("twiceGate", p.twiceGate());
        }
        ArrayNode rs = n.putArray("residuals");
        for (Residual r : residuals) {
            rs.addObject().put("family", r.family()).put("name", r.name()).put("detail", r.detail()).set("figures", JSON.valueToTree(r.figures()));
        }
        ArrayNode ms = n.putArray("measurements");
        for (Residual r : measurements) {
            ms.addObject().put("family", r.family()).put("name", r.name()).put("detail", r.detail()).set("figures", JSON.valueToTree(r.figures()));
        }
        try {
            Files.createDirectories(dir);
            write(dir.resolve("part-" + part.replaceAll("[^A-Za-z0-9_.-]", "_") + ".json"), JSON.writeValueAsString(n));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Joins every part in {@code dir} into {@link #RESULT} and {@code leakage-v7.md}; returns the result. */
    public static synchronized JsonNode join(Path dir) {
        List<JsonNode> parts = new ArrayList<>();
        try (var files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.getFileName().toString().startsWith("part-") && p.toString().endsWith(".json")).sorted().toList()) {
                parts.add(JSON.readTree(Files.readString(f, StandardCharsets.UTF_8)));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Map<String, ObjectNode> families = new TreeMap<>();
        for (String f : FAMILIES) {
            families.put(f, family());
        }
        ArrayNode findings = JSON.createArrayNode(), errors = JSON.createArrayNode(), shared = JSON.createArrayNode();
        ArrayNode residuals = JSON.createArrayNode(), measurements = JSON.createArrayNode(), oneSided = JSON.createArrayNode();
        int timing = 0;
        boolean plantedShift = false, plantedControl = false;
        for (JsonNode part : parts) {
            for (JsonNode p : part.path("probes")) {
                ObjectNode fam = families.computeIfAbsent(p.path("family").asText(), k -> family());
                Outcome o = Outcome.valueOf(p.path("outcome").asText());
                fam.put("probes", fam.path("probes").asInt() + 1);
                fam.put(key(o), fam.path(key(o)).asInt() + 1);
                if ("TIMING".equals(p.path("kind").asText())) {
                    timing++;
                    plantedControl |= o == Outcome.CONTROL_FIRED;
                    // S13 review item 3: only the planted shift of twice the gate shows a 1 ms leak could be seen on this machine today
                    plantedShift |= o == Outcome.CONTROL_FIRED && p.path("twiceGate").asBoolean();
                }
                ObjectNode line = JSON.createObjectNode().put("family", p.path("family").asText()).put("kind", p.path("kind").asText("LEAKAGE"))
                        .put("probe", p.path("name").asText()).put("outcome", o.name()).put("detail", p.path("detail").asText());
                switch (o) {
                    case FINDING, CONTROL_SILENT -> findings.add(line);
                    case ERROR, SKIPPED -> errors.add(line);
                    case SHARED -> {
                        shared.add(line);
                        if (p.path("oneSided").asBoolean()) {
                            oneSided.add(line);
                        }
                    }
                    default -> {
                    }
                }
            }
            part.path("measurements").forEach(measurements::add);
            for (JsonNode r : part.path("residuals")) {
                residuals.add(r);
                ObjectNode fam = families.computeIfAbsent(r.path("family").asText(), k -> family());
                fam.put("residuals", fam.path("residuals").asInt() + 1);
            }
        }
        List<String> missing = new ArrayList<>(), silent = new ArrayList<>();
        for (Map.Entry<String, ObjectNode> f : families.entrySet()) {
            ObjectNode fam = f.getValue();
            if (fam.path("probes").asInt() == 0) {
                missing.add(f.getKey());
            } else if (fam.path(key(Outcome.CONTROL_FIRED)).asInt() == 0 && !(f.getKey().equals("timing") && fam.path(key(Outcome.SHARED)).asInt() > 0)) {
                silent.add(f.getKey());                       // a family whose control never fired has proved nothing; only timing is excused (item 6)
            }
            fam.put("controlFired", fam.path(key(Outcome.CONTROL_FIRED)).asInt() > 0 && fam.path(key(Outcome.CONTROL_SILENT)).asInt() == 0);
        }
        boolean failed = !findings.isEmpty() || !errors.isEmpty() || !missing.isEmpty() || !silent.isEmpty();
        String verdict = verdict(!parts.isEmpty(), failed, !shared.isEmpty(), plantedShift);
        ObjectNode out = JSON.createObjectNode().put("suite", "leakage").put("version", "v7").put("at", Instant.now().toString())
                .put("pass", "PASS".equals(verdict)).put("verdict", verdict).put("findingCount", findings.size()).put("errorCount", errors.size())
                .put("sharedCount", shared.size()).put("oneSidedCount", oneSided.size()).put("timingProbes", timing)
                .put("plantedTimingShiftDetected", plantedShift).put("plantedTwiceGateShiftDetected", plantedShift).put("plantedLeakDetected", plantedControl);
        missing.forEach(out.putArray("missingFamilies")::add);
        silent.forEach(out.putArray("familiesWithoutAControl")::add);
        ObjectNode fams = out.putObject("families");
        families.forEach(fams::set);
        out.set("findings", findings);
        out.set("errors", errors);
        out.set("shared", shared);
        out.set("oneSided", oneSided);
        out.set("residuals", residuals);
        out.set("measurements", measurements);
        try {
            write(dir.resolve(RESULT), JSON.writeValueAsString(out));
            write(dir.resolve("leakage-v7.md"), markdown(out));
            write(dir.resolve(VERDICT), verdict + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    /**
     * The run's one word: NOTRUN when no part was written at all; FAIL on any finding, error, skipped probe, missing family or family with no
     * fired control; PASS when nothing was left undecided; otherwise SHARED if the planted shift of twice the gate was detected in the same run, VOID if not.
     */
    static String verdict(boolean anyPart, boolean failed, boolean shared, boolean plantedShift) {
        if (!anyPart) {
            return "NOTRUN";
        }
        return failed ? "FAIL" : !shared ? "PASS" : plantedShift ? "SHARED" : "VOID";
    }

    private static ObjectNode family() {
        ObjectNode n = JSON.createObjectNode().put("probes", 0);
        for (Outcome o : Outcome.values()) {
            n.put(key(o), 0);
        }
        return n.put("residuals", 0);
    }

    private static String key(Outcome o) {
        return switch (o) {
            case CLEAN -> "clean";
            case FINDING -> "findings";
            case ERROR -> "errors";
            case CONTROL_FIRED -> "controlsFired";
            case CONTROL_SILENT -> "controlsSilent";
            case SHARED -> "shared";
            case SKIPPED -> "skipped";
        };
    }

    /** The result as markdown: the verdict, each family's counts, then every finding, error, refused judgement and residual. */
    public static String markdown(JsonNode r) {
        String verdict = r.path("verdict").asText();
        StringBuilder b = new StringBuilder("# Leakage suite v7\n\n")
                .append(switch (verdict) {
                    case "PASS" -> "**Pass.** ";
                    case "SHARED" -> "**Shared machine: not judged.** The planted shift of twice the gate was detected in this run. ";
                    case "VOID" -> "**Void: not a pass.** The machine was too loaded to detect even the planted shift of twice the gate. ";
                    case "NOTRUN" -> "**Not run.** No family wrote a part. ";
                    default -> "**Fail.** ";
                })
                .append(r.path("findingCount").asInt()).append(" findings, ").append(r.path("errorCount").asInt()).append(" errors, ")
                .append(r.path("sharedCount").asInt()).append(" timing probes the machine left undecided (").append(r.path("oneSidedCount").asInt())
                .append(" one-sided).\n\n")
                .append("| Family | Probes | Clean | Findings | Errors | Shared | Controls fired | Residuals |\n|---|---|---|---|---|---|---|---|\n");
        r.path("families").fields().forEachRemaining(f -> b.append("| ").append(f.getKey()).append(" | ").append(f.getValue().path("probes").asInt())
                .append(" | ").append(f.getValue().path("clean").asInt()).append(" | ").append(f.getValue().path("findings").asInt())
                .append(" | ").append(f.getValue().path("errors").asInt() + f.getValue().path("skipped").asInt()).append(" | ")
                .append(f.getValue().path("shared").asInt()).append(" | ")
                .append(f.getValue().path("controlFired").asBoolean() ? "yes" : "**no**").append(" | ").append(f.getValue().path("residuals").asInt()).append(" |\n"));
        r.path("missingFamilies").forEach(m -> b.append("\nFamily not run: ").append(m.asText()).append('.'));
        for (String section : List.of("findings", "errors", "shared")) {
            if (!r.path(section).isEmpty()) {
                b.append("\n## ").append(Character.toUpperCase(section.charAt(0))).append(section.substring(1)).append("\n\n");
                r.path(section).forEach(f -> b.append("- **").append(f.path("family").asText()).append("** ").append(f.path("probe").asText()).append(" (")
                        .append(f.path("outcome").asText()).append("): ").append(f.path("detail").asText().replace('\n', ' ')).append('\n'));
            }
        }
        if (!r.path("oneSided").isEmpty()) {
            // S16 ruling 6: whoever closes on SHARED sees these first: a shift the load only kept from being judged
            b.append("\n## One-sided undecided probes (every measurement past the gate on the same side)\n\n");
            r.path("oneSided").forEach(f -> b.append("- **").append(f.path("family").asText()).append("** ").append(f.path("probe").asText()).append('\n'));
        }
        if (!r.path("residuals").isEmpty()) {
            b.append("\n## Stated residuals\n\n");
            r.path("residuals").forEach(x -> b.append("- **").append(x.path("family").asText()).append("** ").append(x.path("name").asText()).append(": ")
                    .append(x.path("detail").asText()).append(' ').append(x.path("figures")).append('\n'));
        }
        if (!r.path("measurements").isEmpty()) {
            b.append("\n## Measurements beside the gates\n\n");
            r.path("measurements").forEach(x -> b.append("- **").append(x.path("family").asText()).append("** ").append(x.path("name").asText()).append(": ")
                    .append(x.path("detail").asText()).append(' ').append(x.path("figures")).append('\n'));
        }
        return b.toString();
    }

    private static void write(Path to, String text) throws IOException {
        // written beside and moved, so a reader never sees half a file
        Path tmp = to.resolveSibling(to.getFileName() + ".part");
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        Files.move(tmp, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Small helper for figures: an ordered map from pairs. */
    public static Map<String, Object> figures(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    public static void main(String[] args) {
        Path dir = args.length > 0 ? Path.of(args[0]) : dir();
        JsonNode r = join(dir);
        System.out.println(markdown(r));
        String verdict = r.path("verdict").asText();
        System.exit(switch (verdict) {
            case "PASS" -> 0;
            case "SHARED" -> 3;
            case "VOID" -> 4;
            case "NOTRUN" -> 2;
            default -> 1;
        });
    }
}
