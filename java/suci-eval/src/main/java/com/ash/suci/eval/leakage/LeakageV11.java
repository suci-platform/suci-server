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
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Leakage v11 (S17 contract §10, "Proof"; the design is {@code S17_Leakage.md}, "Leakage v11 design"): what information walls, break-glass,
 * legal holds, certificates of destruction, DSAR search, erasure and the review workflow may tell a caller. A wall only takes away, a hold only
 * keeps, and nothing S17 adds reads content by a path of its own: every probe asks for a hidden thing beside a thing that is not there, and the
 * two answers may differ in nothing the caller can observe (status, sentence, body, headers, time, and the audit lines the caller can reach).
 * Each family's probes run where their server runs (suci-app's {@code LeakageV11*} tests) and write a part here as JSON; the parts are joined
 * into one machine-readable result, {@code leakage-v11.json}, with a markdown beside it.
 *
 * <p>The families: {@code wall}, {@code breakglass}, {@code hold}, {@code certificate}, {@code dsar}, {@code erasure}, {@code review} and
 * {@code timing}, each with its planted controls ({@link #CONTROLS}) and a live-side probe. The timing gate is v10's, unchanged: the
 * order-balanced paired shift of the medians, two-sided, within max(0.5 ms, 2% of the median), K-S beside it. A timing probe may come back
 * {@link Outcome#SHARED} (the machine was too loaded for its figures to decide); by S16's ruling 6 a SHARED run counts only when nothing was
 * found, every probe that is not a timing probe is clean, every family's controls fired, the planted shift of twice the gate was detected in the
 * same run, and every one-sided SHARED probe has its own line in LIMITS naming {@code leakage-v11:<key>}. Otherwise the run is {@code VOID}.
 *
 * <p>New in v11 (design §8 rule 6): a family with several controls needs every one of them. {@link #join} fails a family in which any
 * control is CONTROL_SILENT (as v10) <i>and</i> a family in which a control named in {@link #CONTROLS} wrote no probe at all, so a control that
 * went missing (a class that never ran, a plant renamed) cannot hide behind another that fired. Only a timing probe may refuse to judge (rule
 * 7): a SHARED from any other probe is an ERROR. Recorded, not judged (rule 8): {@code r0}, {@code r-totals}, {@code r-sysadmin-dsar},
 * {@code d9} and {@code t4d} (v11 ruling 10: {@code t4e} carries the gate), written as residuals or measurements.
 *
 * <p>The verdict is written alone, one word, to {@link #VERDICT}: {@code PASS}, {@code FAIL}, {@code SHARED}, {@code VOID} or {@code NOTRUN}.
 * The scripts and the sprint gate read that file and nothing else: the JSON holds other keys (each timing probe's own {@code probeVerdict})
 * that a text search would mistake for the run's. {@code java com.ash.suci.eval.leakage.LeakageV11 <dir> [LIMITS.md]} joins the parts again,
 * prints the summary and exits 0 pass, 1 fail, 2 not run, 3 shared, 4 void.
 *
 * <p>Leakage v12 ({@link LeakageV12}) is v11 plus the {@code pilot} family; it joins with the same rules through {@link Spec}.
 */
public final class LeakageV11 {

    /** The families a complete v11 run holds. */
    public static final List<String> FAMILIES = List.of("wall", "breakglass", "hold", "certificate", "dsar", "erasure", "review", "timing");

    /**
     * Every planted control by family (design §5): a family passes only when each named control wrote a probe and fired (rule 6). The
     * erasure family's three plants are one each for {@code e2}, {@code e4} and {@code e5}.
     */
    public static final Map<String, List<String>> CONTROLS = controls();

    private static Map<String, List<String>> controls() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put("wall", List.of("planted-wall"));
        m.put("breakglass", List.of("planted-through-wall", "planted-unmarked"));
        m.put("hold", List.of("planted-destroyed"));
        m.put("certificate", List.of("planted-citation"));
        m.put("dsar", List.of("planted-places"));
        m.put("erasure", List.of("planted-residue-tables", "planted-residue-lake", "planted-residue-logs"));
        m.put("review", List.of("planted-published"));
        m.put("timing", List.of("planted-2x"));
        return java.util.Collections.unmodifiableMap(m);
    }

    /** The joined result's file name. */
    public static final String RESULT = "leakage-v11.json";

    /** The markdown beside it. */
    public static final String MARKDOWN = "leakage-v11.md";

    /** The run's verdict alone, one word and a line end, written after the result and the markdown. */
    public static final String VERDICT = "leakage-v11.verdict";

    /** What a LIMITS line names a one-sided SHARED probe by: this prefix and the probe's key, as in {@code leakage-v11:t1}. */
    public static final String LIMITS_TAG = "leakage-v11:";

    /** The probes recorded and never judged (design §8 rule 8). */
    public static final Set<String> RECORDED = Set.of("r0", "r-totals", "r-sysadmin-dsar", "d9", "t4d");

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
     * One probe. {@code key} names it in LIMITS ({@link #LIMITS_TAG}) and in {@link #CONTROLS}; {@code oneSided} marks a SHARED timing probe
     * whose every measurement lay past the gate on the same side; {@code twiceGate} marks the planted shift of twice the gate (S16 ruling 6).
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

    /**
     * What one suite joins by: its version word, families, controls, file names and the LIMITS tags a one-sided probe may be named by (the
     * first is its own; v12 also accepts v11's, since it holds v11's timing family).
     */
    record Spec(String version, List<String> families, Map<String, List<String>> controls, String result, String markdown, String verdict,
            List<String> limitsTags, String title) {
    }

    static final Spec SPEC = new Spec("v11", FAMILIES, CONTROLS, RESULT, MARKDOWN, VERDICT, List.of(LIMITS_TAG), "Leakage suite v11");

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private LeakageV11() {
    }

    /** Where the parts and the result go: {@code suci.leakage.v11.dir}, else {@code SUCI_LEAKAGE_V11_DIR}, else {@code target/leakage-v11}. */
    public static Path dir() {
        return dirOf("suci.leakage.v11.dir", "SUCI_LEAKAGE_V11_DIR", "target/leakage-v11");
    }

    static Path dirOf(String property, String variable, String fallback) {
        String env = System.getenv(variable);
        String prop = System.getProperty(property);
        return Path.of(prop != null && !prop.isBlank() ? prop : env != null && !env.isBlank() ? env : fallback);
    }

    /**
     * The LIMITS file one-sided SHARED probes must be named in: {@code suci.leakage.v11.limits}, else {@code SUCI_LEAKAGE_V11_LIMITS}, else the
     * first {@code docs/LIMITS.md} found from the working folder upwards (four levels); null when there is none.
     */
    public static Path limits() {
        return limitsOf("suci.leakage.v11.limits", "SUCI_LEAKAGE_V11_LIMITS");
    }

    static Path limitsOf(String property, String variable) {
        String prop = System.getProperty(property);
        String env = System.getenv(variable);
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
        return join(dir, limits, SPEC);
    }

    /** The join of {@link #join(Path, Path)} for any suite that shares v11's rules (v11 and v12). */
    static synchronized JsonNode join(Path dir, Path limits, Spec spec) {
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
        for (String f : spec.families()) {
            families.put(f, family());
        }
        Map<String, Set<String>> controlKeys = new TreeMap<>();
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
                    // rule 7: only a timing probe may refuse to judge; anything else that aborts so could not run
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
                if (o == Outcome.CONTROL_FIRED || o == Outcome.CONTROL_SILENT || o == Outcome.SHARED && p.path("twiceGate").asBoolean()) {
                    controlKeys.computeIfAbsent(famName, k -> new TreeSet<>()).add(probeKey);
                } else if (spec.controls().getOrDefault(famName, List.of()).contains(probeKey)) {
                    // a named control that ended ERROR or SKIPPED still wrote its probe; its outcome fails the run by itself
                    controlKeys.computeIfAbsent(famName, k -> new TreeSet<>()).add(probeKey);
                }
                ObjectNode line = JSON.createObjectNode().put("family", famName).put("kind", p.path("kind").asText("LEAKAGE"))
                        .put("probe", p.path("name").asText()).put("key", probeKey).put("outcome", o.name()).put("detail", detail);
                switch (o) {
                    case FINDING, CONTROL_SILENT -> findings.add(line);
                    case ERROR, SKIPPED -> errors.add(line);
                    case SHARED -> {
                        shared.add(line);
                        if (p.path("oneSided").asBoolean()) {
                            boolean listed = spec.limitsTags().stream().anyMatch(tag -> listed(limitsText, tag, probeKey));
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
        List<String> missing = new ArrayList<>(), silent = new ArrayList<>(), missingControls = new ArrayList<>();
        for (Map.Entry<String, ObjectNode> f : families.entrySet()) {
            ObjectNode fam = f.getValue();
            boolean excused = "timing".equals(f.getKey()) && fam.path(key(Outcome.SHARED)).asInt() > 0;
            if (fam.path("probes").asInt() == 0) {
                missing.add(f.getKey());
                continue;
            }
            if (fam.path(key(Outcome.CONTROL_FIRED)).asInt() == 0 && !excused) {
                silent.add(f.getKey());                       // a family whose control never fired has proved nothing
            }
            // rule 6: every control the family names must have written a probe (and, by the outcomes above, fired)
            Set<String> seen = controlKeys.getOrDefault(f.getKey(), Set.of());
            List<String> absent = spec.controls().getOrDefault(f.getKey(), List.of()).stream().filter(k -> !seen.contains(k)).toList();
            ArrayNode a = fam.putArray("controlsMissing");
            absent.forEach(a::add);
            if (!absent.isEmpty() && !excused) {
                absent.forEach(k -> missingControls.add(f.getKey() + ":" + k));
            }
            fam.put("controlFired", fam.path(key(Outcome.CONTROL_FIRED)).asInt() > 0 && fam.path(key(Outcome.CONTROL_SILENT)).asInt() == 0
                    && absent.isEmpty());
        }
        boolean failed = !findings.isEmpty() || !errors.isEmpty() || !missing.isEmpty() || !silent.isEmpty() || !missingControls.isEmpty();
        String verdict = verdict(!parts.isEmpty(), failed, !shared.isEmpty(), twiceGate, unlisted.isEmpty());
        ObjectNode out = JSON.createObjectNode().put("suite", "leakage").put("version", spec.version()).put("at", Instant.now().toString())
                .put("pass", "PASS".equals(verdict)).put("verdict", verdict).put("findingCount", findings.size()).put("errorCount", errors.size())
                .put("sharedCount", shared.size()).put("oneSidedCount", oneSided.size()).put("oneSidedWithoutALimitsLine", unlisted.size())
                .put("timingProbes", timing).put("plantedTwiceGateShiftDetected", twiceGate)
                .put("limits", limits == null ? null : limits.toString());
        missing.forEach(out.putArray("missingFamilies")::add);
        silent.forEach(out.putArray("familiesWithoutAControl")::add);
        missingControls.forEach(out.putArray("controlsThatWroteNoProbe")::add);
        ObjectNode fams = out.putObject("families");
        families.forEach(fams::set);
        out.set("findings", findings);
        out.set("errors", errors);
        out.set("shared", shared);
        out.set("oneSided", oneSided);
        out.set("residuals", residuals);
        out.set("measurements", measurements);
        try {
            write(dir.resolve(spec.result()), JSON.writeValueAsString(out));
            write(dir.resolve(spec.markdown()), markdown(out, spec));
            write(dir.resolve(spec.verdict()), verdict + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    /** Whether the LIMITS text has a line naming the probe: {@link #LIMITS_TAG} and its key, not followed by more of a key. */
    static boolean listed(String limitsText, String key) {
        return listed(limitsText, LIMITS_TAG, key);
    }

    static boolean listed(String limitsText, String prefix, String key) {
        String tag = prefix + key;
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
     * The run's one word: NOTRUN when no part was written at all; FAIL on any finding, error, skipped probe, missing family, family with no
     * fired control or named control that wrote no probe; PASS when nothing was left undecided; otherwise SHARED if the planted shift of twice
     * the gate was detected in the same run and every one-sided SHARED probe has its LIMITS line, VOID if not (S16 ruling 6).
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

    /** The result as markdown (v11's title). */
    public static String markdown(JsonNode r) {
        return markdown(r, SPEC);
    }

    /** The result as markdown: the verdict, each family's counts, then every finding, error, refused judgement, one-sided probe and residual. */
    static String markdown(JsonNode r, Spec spec) {
        String verdict = r.path("verdict").asText();
        StringBuilder b = new StringBuilder("# " + spec.title() + "\n\n")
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
        r.path("families").properties().forEach(f -> b.append("| ").append(f.getKey()).append(" | ").append(f.getValue().path("probes").asInt())
                .append(" | ").append(f.getValue().path("clean").asInt()).append(" | ").append(f.getValue().path("findings").asInt())
                .append(" | ").append(f.getValue().path("errors").asInt() + f.getValue().path("skipped").asInt()).append(" | ")
                .append(f.getValue().path("shared").asInt()).append(" | ")
                .append(f.getValue().path("controlFired").asBoolean() ? "yes" : "**no**").append(" | ").append(f.getValue().path("residuals").asInt()).append(" |\n"));
        r.path("missingFamilies").forEach(m -> b.append("\nFamily not run: ").append(m.asText()).append('.'));
        r.path("familiesWithoutAControl").forEach(m -> b.append("\nFamily whose control never fired: ").append(m.asText()).append('.'));
        r.path("controlsThatWroteNoProbe").forEach(m -> b.append("\nNamed control that wrote no probe: ").append(m.asText()).append('.'));
        for (String section : List.of("findings", "errors", "shared")) {
            if (!r.path(section).isEmpty()) {
                b.append("\n## ").append(Character.toUpperCase(section.charAt(0))).append(section.substring(1)).append("\n\n");
                r.path(section).forEach(f -> b.append("- **").append(f.path("family").asText()).append("** ").append(f.path("probe").asText()).append(" (")
                        .append(f.path("outcome").asText()).append("): ").append(f.path("detail").asText().replace('\n', ' ')).append('\n'));
            }
        }
        if (!r.path("oneSided").isEmpty()) {
            b.append("\n## One-sided SHARED probes\n\nEach needs its own LIMITS line naming `").append(spec.limitsTags().getFirst())
                    .append("<key>`, or a fix (S16 ruling 6).\n\n");
            r.path("oneSided").forEach(f -> b.append("- `").append(spec.limitsTags().getFirst()).append(f.path("key").asText()).append("` ")
                    .append(f.path("probe").asText()).append(": ").append(f.path("limitsLine").asBoolean() ? "LIMITS line found" : "**no LIMITS line**")
                    .append('\n'));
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
