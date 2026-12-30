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
 * Leakage v9 (S15 contract §7, "Proof"): what may leave the host once an embedder or a language model is hosted. No real provider and no
 * network: {@code FakeEmbeddingsServer} and {@code FakeMessagesServer} listen on a loopback port and record every request, so a probe reads
 * exactly what would have left. Each family's probes run where their server runs (suci-app's {@code LeakageV9*} tests) and write a part here
 * as JSON; the parts are joined into one machine-readable result, {@code leakage-v9.json}, with a markdown beside it.
 *
 * <p>The families: {@code embedding} (no sealed, personal-data or kept-inside passage text, and no title of an Edition kept inside, in any
 * recorded request (S15 review L6: the title of an Edition policy lets out travels with its passages); no principal, node path, chunk id, card
 * id or Call Number in any; a reader's query only to the configured hosted embedder, and never through the Librarian; a narrowing at once; the
 * key in no log, audit line, job detail, setting, status or error; a provider error that echoes its input stored nowhere; a 307 refused with
 * nothing sent on; plain http off this host refused at start; and the planted leak, a hosted embedder that tells the policy check it is local);
 * {@code llm} (the same through the gateway to the Messages API: sealed and narrower-policy passages never sent, no identifier in a request,
 * the key and an echoing error body nowhere, a 307, {@code ANSWER} refused on a provider that is not local, and the planted leak, a passage sent
 * with the gateway's policy check bypassed); {@code routes} (a policy read and write on a hidden node against a missing one, status as a reader
 * and an administrator who cannot see a node see it, the "meaning partial" flag for readers of different scopes, the S11 route and plan-shape
 * probes at 384, the plan shape and {@code varbit <~> bit} with no cast at 384 and at 1024, each with its planted leak); {@code timing} (the
 * four probes of §7 and the planted shift of twice the gate, kind {@code TIMING}).
 *
 * <p>The timing gate is S11's, as S13 uses it: the order-balanced paired shift of the medians, two-sided, within max(0.5 ms, 2% of the median);
 * K-S (pooled, 600 a side) is reported beside it and decides nothing. A timing probe may also come back {@link Outcome#SHARED}: the machine was
 * too loaded for its figures to decide, so it refused to judge. By the S16 contract's ruling 6 a SHARED run counts only when nothing was found,
 * every probe that is not a timing probe is clean, every family's control fired, the planted shift of twice the gate was detected in the same
 * run, and every one-sided SHARED probe (every measurement past the gate on the same side) has its own line in LIMITS, naming it
 * {@code leakage-v9:<key>}. Otherwise the run is {@code VOID}. A SHARED outcome from a probe that is not a timing probe is an error, and only
 * the {@code timing} family is excused a fired control while it holds a SHARED probe.
 *
 * <p>The verdict is written alone, one word, to {@link #VERDICT}: {@code PASS}, {@code FAIL}, {@code SHARED}, {@code VOID} or {@code NOTRUN}.
 * The scripts and the sprint gate read that file and nothing else: the JSON holds other keys (each timing probe's own {@code probeVerdict})
 * that a text search would mistake for the run's. {@code java com.ash.suci.eval.leakage.LeakageV9 <dir> [LIMITS.md]} joins the parts again,
 * prints the summary and exits 0 pass, 1 fail, 2 not run, 3 shared, 4 void.
 */
public final class LeakageV9 {

    /** The families a complete v9 run holds. */
    public static final List<String> FAMILIES = List.of("embedding", "llm", "routes", "timing");

    /** The joined result's file name. */
    public static final String RESULT = "leakage-v9.json";

    /** The markdown beside it. */
    public static final String MARKDOWN = "leakage-v9.md";

    /** The run's verdict alone, one word and a line end, written after the result and the markdown. */
    public static final String VERDICT = "leakage-v9.verdict";

    /** What a LIMITS line names a one-sided SHARED probe by: this prefix and the probe's key, as in {@code leakage-v9:t1}. */
    public static final String LIMITS_TAG = "leakage-v9:";

    /** The kind of a probe: what it reads (answers, statuses, sentences) or how long it takes. */
    public enum Kind {
        LEAKAGE, TIMING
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
     * One probe. {@code key} names it in LIMITS ({@link #LIMITS_TAG}); {@code oneSided} marks a SHARED timing probe whose every measurement lay
     * past the gate on the same side; {@code twiceGate} marks the planted shift of twice the gate (S16 ruling 6).
     */
    public record Probe(String family, Kind kind, String name, String key, Outcome outcome, String detail, boolean oneSided, boolean twiceGate) {

        public Probe {
            key = key == null || key.isBlank() ? name : key;
            detail = detail == null ? "" : detail;
        }

        /** A probe with no key of its own, neither one-sided nor the planted shift. */
        public Probe(String family, Kind kind, String name, Outcome outcome, String detail) {
            this(family, kind, name, name, outcome, detail, false, false);
        }
    }

    /** A residual the contract states, with its figures; also a measurement reported beside a gate. */
    public record Residual(String family, String name, String detail, Map<String, Object> figures) {
    }

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private LeakageV9() {
    }

    /** Where the parts and the result go: {@code suci.leakage.v9.dir}, else {@code SUCI_LEAKAGE_V9_DIR}, else {@code target/leakage-v9}. */
    public static Path dir() {
        String env = System.getenv("SUCI_LEAKAGE_V9_DIR");
        String prop = System.getProperty("suci.leakage.v9.dir");
        return Path.of(prop != null && !prop.isBlank() ? prop : env != null && !env.isBlank() ? env : "target/leakage-v9");
    }

    /**
     * The LIMITS file one-sided SHARED probes must be named in: {@code suci.leakage.v9.limits}, else {@code SUCI_LEAKAGE_V9_LIMITS}, else the
     * first {@code docs/LIMITS.md} found from the working folder upwards (four levels); null when there is none.
     */
    public static Path limits() {
        String prop = System.getProperty("suci.leakage.v9.limits");
        String env = System.getenv("SUCI_LEAKAGE_V9_LIMITS");
        String given = prop != null && !prop.isBlank() ? prop : env != null && !env.isBlank() ? env : null;
        if (given != null) {
            return Path.of(given);
        }
        Path at = Path.of("").toAbsolutePath();
        for (int i = 0; i < 5 && at != null; i++, at = at.getParent()) {
            Path f = at.resolve("docs").resolve("LIMITS.md");
            if (Files.isRegularFile(f)) {
                return f;
            }
        }
        return null;
    }

    /** Writes one part (a test class's probes) under its own name, so parts from several classes and runs never overwrite each other. */
    public static synchronized void writePart(Path dir, String part, List<Probe> probes, List<Residual> residuals, List<Residual> measurements) {
        ObjectNode n = JSON.createObjectNode().put("part", part).put("at", Instant.now().toString());
        ArrayNode ps = n.putArray("probes");
        for (Probe p : probes) {
            ps.addObject().put("family", p.family()).put("kind", p.kind().name()).put("name", p.name()).put("key", p.key())
                    .put("outcome", p.outcome().name()).put("detail", p.detail()).put("oneSided", p.oneSided()).put("twiceGate", p.twiceGate());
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

    /** {@link #join(Path, Path)} with {@link #limits()}. */
    public static synchronized JsonNode join(Path dir) {
        return join(dir, limits());
    }

    /** Joins every part in {@code dir} into {@link #RESULT}, {@link #MARKDOWN} and {@link #VERDICT}; returns the result. */
    public static synchronized JsonNode join(Path dir, Path limits) {
        List<JsonNode> parts = new ArrayList<>();
        try {
            Files.createDirectories(dir);
            try (var files = Files.list(dir)) {
                for (Path f : files.filter(p -> p.getFileName().toString().startsWith("part-") && p.toString().endsWith(".json")).sorted().toList()) {
                    parts.add(JSON.readTree(Files.readString(f, StandardCharsets.UTF_8)));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String limitsText = "";
        if (limits != null && Files.isRegularFile(limits)) {
            try {
                limitsText = Files.readString(limits, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        Map<String, ObjectNode> families = new TreeMap<>();
        for (String f : FAMILIES) {
            families.put(f, family());
        }
        ArrayNode findings = JSON.createArrayNode(), errors = JSON.createArrayNode(), shared = JSON.createArrayNode();
        ArrayNode residuals = JSON.createArrayNode(), measurements = JSON.createArrayNode();
        ArrayNode oneSided = JSON.createArrayNode();
        List<String> unlisted = new ArrayList<>();
        int timing = 0;
        boolean twiceGate = false;
        for (JsonNode part : parts) {
            for (JsonNode p : part.path("probes")) {
                String famName = p.path("family").asText();
                ObjectNode fam = families.computeIfAbsent(famName, k -> family());
                Outcome o = Outcome.valueOf(p.path("outcome").asText());
                boolean isTiming = "TIMING".equals(p.path("kind").asText());
                String detail = p.path("detail").asText();
                if (o == Outcome.SHARED && !isTiming) {
                    // only a timing probe may refuse to judge (S13 review item 6): anything else that aborts so could not run
                    o = Outcome.ERROR;
                    detail = "A probe that is not a timing probe may not end SHARED: " + detail;
                }
                fam.put("probes", fam.path("probes").asInt() + 1);
                fam.put(key(o), fam.path(key(o)).asInt() + 1);
                if (isTiming) {
                    timing++;
                }
                if (p.path("twiceGate").asBoolean() && o == Outcome.CONTROL_FIRED) {
                    twiceGate = true;
                }
                String probeKey = p.path("key").asText(p.path("name").asText());
                ObjectNode line = JSON.createObjectNode().put("family", famName).put("kind", p.path("kind").asText("LEAKAGE"))
                        .put("probe", p.path("name").asText()).put("key", probeKey).put("outcome", o.name()).put("detail", detail);
                switch (o) {
                    case FINDING, CONTROL_SILENT -> findings.add(line);
                    case ERROR, SKIPPED -> errors.add(line);
                    case SHARED -> {
                        shared.add(line);
                        if (p.path("oneSided").asBoolean()) {
                            boolean listed = listed(limitsText, probeKey);
                            oneSided.add(line.deepCopy().put("limitsLine", listed));
                            if (!listed) {
                                unlisted.add(probeKey);
                            }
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
            boolean excused = "timing".equals(f.getKey()) && fam.path(key(Outcome.SHARED)).asInt() > 0;
            if (fam.path("probes").asInt() == 0) {
                missing.add(f.getKey());
            } else if (fam.path(key(Outcome.CONTROL_FIRED)).asInt() == 0 && !excused) {
                silent.add(f.getKey());                       // a family whose control never fired has proved nothing
            }
            fam.put("controlFired", fam.path(key(Outcome.CONTROL_FIRED)).asInt() > 0 && fam.path(key(Outcome.CONTROL_SILENT)).asInt() == 0);
        }
        boolean failed = !findings.isEmpty() || !errors.isEmpty() || !missing.isEmpty() || !silent.isEmpty();
        String verdict = verdict(!parts.isEmpty(), failed, !shared.isEmpty(), twiceGate, unlisted.isEmpty());
        ObjectNode out = JSON.createObjectNode().put("suite", "leakage").put("version", "v9").put("at", Instant.now().toString())
                .put("pass", "PASS".equals(verdict)).put("verdict", verdict).put("findingCount", findings.size()).put("errorCount", errors.size())
                .put("sharedCount", shared.size()).put("oneSidedCount", oneSided.size()).put("oneSidedWithoutALimitsLine", unlisted.size())
                .put("timingProbes", timing).put("plantedTwiceGateShiftDetected", twiceGate)
                .put("limits", limits == null ? null : limits.toString());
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
            write(dir.resolve(MARKDOWN), markdown(out));
            write(dir.resolve(VERDICT), verdict + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    /** Whether the LIMITS text has a line naming the probe: {@link #LIMITS_TAG} and its key, not followed by more of a key. */
    static boolean listed(String limitsText, String key) {
        String tag = LIMITS_TAG + key;
        for (String line : limitsText.split("\n")) {
            int at = line.indexOf(tag);
            while (at >= 0) {
                int end = at + tag.length();
                if (end >= line.length() || !Character.isLetterOrDigit(line.charAt(end)) && line.charAt(end) != '-' && line.charAt(end) != '_') {
                    return true;
                }
                at = line.indexOf(tag, end);
            }
        }
        return false;
    }

    /**
     * The run's one word: NOTRUN when no part was written at all; FAIL on any finding, error, skipped probe, missing family or family with no
     * fired control; PASS when nothing was left undecided; otherwise SHARED if the planted shift of twice the gate was detected in the same run
     * and every one-sided SHARED probe has its LIMITS line, VOID if not (S16 ruling 6).
     */
    static String verdict(boolean anyPart, boolean failed, boolean shared, boolean twiceGateDetected, boolean everyOneSidedListed) {
        if (!anyPart) {
            return "NOTRUN";
        }
        if (failed) {
            return "FAIL";
        }
        if (!shared) {
            return "PASS";
        }
        return twiceGateDetected && everyOneSidedListed ? "SHARED" : "VOID";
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

    /** The result as markdown: the verdict, each family's counts, then every finding, error, refused judgement, one-sided probe and residual. */
    public static String markdown(JsonNode r) {
        String verdict = r.path("verdict").asText();
        StringBuilder b = new StringBuilder("# Leakage suite v9\n\n")
                .append(switch (verdict) {
                    case "PASS" -> "**Pass.** ";
                    case "SHARED" -> "**Shared machine: not judged.** The planted shift of twice the gate was detected in this run, and every one-sided "
                            + "probe has its LIMITS line. ";
                    case "VOID" -> "**Void: not a pass.** " + (r.path("plantedTwiceGateShiftDetected").asBoolean()
                            ? "A one-sided probe has no line in LIMITS. " : "The machine was too loaded to detect even the planted shift of twice the gate. ");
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
        r.path("familiesWithoutAControl").forEach(m -> b.append("\nFamily whose control never fired: ").append(m.asText()).append('.'));
        for (String section : List.of("findings", "errors", "shared")) {
            if (!r.path(section).isEmpty()) {
                b.append("\n## ").append(Character.toUpperCase(section.charAt(0))).append(section.substring(1)).append("\n\n");
                r.path(section).forEach(f -> b.append("- **").append(f.path("family").asText()).append("** ").append(f.path("probe").asText()).append(" (")
                        .append(f.path("outcome").asText()).append("): ").append(f.path("detail").asText().replace('\n', ' ')).append('\n'));
            }
        }
        if (!r.path("oneSided").isEmpty()) {
            b.append("\n## One-sided SHARED probes\n\nEach needs its own LIMITS line naming `").append(LIMITS_TAG).append("<key>`, or a fix (S16 ruling 6).\n\n");
            r.path("oneSided").forEach(f -> b.append("- `").append(LIMITS_TAG).append(f.path("key").asText()).append("` ").append(f.path("probe").asText())
                    .append(": ").append(f.path("limitsLine").asBoolean() ? "LIMITS line found" : "**no LIMITS line**").append('\n'));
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

    /** The exit status of a verdict: 0 pass, 1 fail, 2 not run, 3 shared, 4 void. */
    public static int status(String verdict) {
        return switch (verdict) {
            case "PASS" -> 0;
            case "SHARED" -> 3;
            case "VOID" -> 4;
            case "NOTRUN" -> 2;
            default -> 1;
        };
    }

    public static void main(String[] args) {
        Path dir = args.length > 0 ? Path.of(args[0]) : dir();
        Path limits = args.length > 1 ? Path.of(args[1]) : limits();
        JsonNode r = join(dir, limits);
        System.out.println(markdown(r));
        System.exit(status(r.path("verdict").asText()));
    }
}
