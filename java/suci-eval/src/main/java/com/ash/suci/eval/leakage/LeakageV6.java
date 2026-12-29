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
 * Leakage v6 (S12 contract §6 item 1): one run over the doors Sprint 12 opened, the change feed, model cards, exam runs and reports, the external
 * graph store and search's inline {@code lex_terms}, by the rule that each door answers only what the caller may read now and nothing it returns may
 * count, time or name what is hidden. Each family's probes run where their server runs (suci-app's {@code LeakageV6*} tests); each writes its part
 * here as JSON, and the parts are joined into one machine-readable result, {@code leakage-v6.json}, with a markdown beside it.
 *
 * <p>The result passes only when every family ran, no probe found anything, no probe failed to run, and each family's planted-leak control fired.
 * Timing residuals the contract states (the external store's hidden-term and hub fan-out) are recorded with their figures and do not block.
 *
 * <p>{@code java com.ash.suci.eval.leakage.LeakageV6 <dir>} joins the parts in {@code dir} again, prints the summary and exits 0 when it passes.
 */
public final class LeakageV6 {

    /** The families a complete v6 run holds. */
    public static final List<String> FAMILIES = List.of("feed", "cards-exams", "store", "search");

    /** The joined result's file name. */
    public static final String RESULT = "leakage-v6.json";

    /** Where the parts and the result go: {@code SUCI_LEAKAGE_V6_DIR}, else {@code target/leakage-v6} under the working folder. */
    public static Path dir() {
        String env = System.getenv("SUCI_LEAKAGE_V6_DIR");
        String prop = System.getProperty("suci.leakage.v6.dir");
        return Path.of(prop != null && !prop.isBlank() ? prop : env != null && !env.isBlank() ? env : "target/leakage-v6");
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
        /** The probe was not run. */
        SKIPPED
    }

    public record Probe(String family, String name, Outcome outcome, String detail) {
    }

    /** A residual the contract states, with the figures it was measured at; also a measurement reported beside a gate (K-S beside the paired shift). */
    public record Residual(String family, String name, String detail, Map<String, Object> figures) {
    }

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private LeakageV6() {
    }

    /** Writes one part (a test class's probes and residuals) under its own name, so parts from several classes and runs never overwrite each other. */
    public static synchronized void writePart(Path dir, String part, List<Probe> probes, List<Residual> residuals, List<Residual> measurements) {
        ObjectNode n = JSON.createObjectNode().put("part", part).put("at", Instant.now().toString());
        ArrayNode ps = n.putArray("probes");
        for (Probe p : probes) {
            ps.addObject().put("family", p.family()).put("name", p.name()).put("outcome", p.outcome().name()).put("detail", p.detail());
        }
        ArrayNode rs = n.putArray("residuals");
        for (Residual r : residuals) {
            ObjectNode o = rs.addObject().put("family", r.family()).put("name", r.name()).put("detail", r.detail());
            o.set("figures", JSON.valueToTree(r.figures()));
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

    /** Joins every part in {@code dir} into {@link #RESULT} and {@code leakage-v6.md}; returns the result. */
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
        ArrayNode findings = JSON.createArrayNode(), errors = JSON.createArrayNode(), residuals = JSON.createArrayNode(), measurements = JSON.createArrayNode();
        for (JsonNode part : parts) {
            for (JsonNode p : part.path("probes")) {
                ObjectNode fam = families.computeIfAbsent(p.path("family").asText(), k -> family());
                Outcome o = Outcome.valueOf(p.path("outcome").asText());
                fam.put("probes", fam.path("probes").asInt() + 1);
                fam.put(key(o), fam.path(key(o)).asInt() + 1);
                ObjectNode line = JSON.createObjectNode().put("family", p.path("family").asText()).put("probe", p.path("name").asText())
                        .put("outcome", o.name()).put("detail", p.path("detail").asText());
                if (o == Outcome.FINDING || o == Outcome.CONTROL_SILENT) {
                    findings.add(line);
                } else if (o == Outcome.ERROR || o == Outcome.SKIPPED) {
                    errors.add(line);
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
            } else if (fam.path(key(Outcome.CONTROL_FIRED)).asInt() == 0) {
                silent.add(f.getKey());                       // a family whose control never fired has proved nothing
            }
            fam.put("controlFired", fam.path(key(Outcome.CONTROL_FIRED)).asInt() > 0 && fam.path(key(Outcome.CONTROL_SILENT)).asInt() == 0);
        }
        boolean pass = findings.isEmpty() && errors.isEmpty() && missing.isEmpty() && silent.isEmpty();
        ObjectNode out = JSON.createObjectNode().put("suite", "leakage").put("version", "v6").put("at", Instant.now().toString())
                .put("pass", pass).put("findingCount", findings.size()).put("errorCount", errors.size());
        missing.forEach(out.putArray("missingFamilies")::add);
        silent.forEach(out.putArray("familiesWithoutAControl")::add);
        ObjectNode fams = out.putObject("families");
        families.forEach(fams::set);
        out.set("findings", findings);
        out.set("errors", errors);
        out.set("residuals", residuals);
        out.set("measurements", measurements);
        try {
            write(dir.resolve(RESULT), JSON.writeValueAsString(out));
            write(dir.resolve("leakage-v6.md"), markdown(out));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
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
            case SKIPPED -> "skipped";
        };
    }

    /** The result as markdown: the verdict, each family's counts, then every finding, error and residual. */
    public static String markdown(JsonNode r) {
        StringBuilder b = new StringBuilder("# Leakage suite v6\n\n").append(r.path("pass").asBoolean() ? "**Pass.** " : "**Fail.** ")
                .append(r.path("findingCount").asInt()).append(" findings, ").append(r.path("errorCount").asInt()).append(" errors.\n\n")
                .append("| Family | Probes | Clean | Findings | Errors | Controls fired | Residuals |\n|---|---|---|---|---|---|---|\n");
        r.path("families").fields().forEachRemaining(f -> b.append("| ").append(f.getKey()).append(" | ").append(f.getValue().path("probes").asInt())
                .append(" | ").append(f.getValue().path("clean").asInt()).append(" | ").append(f.getValue().path("findings").asInt())
                .append(" | ").append(f.getValue().path("errors").asInt() + f.getValue().path("skipped").asInt()).append(" | ")
                .append(f.getValue().path("controlFired").asBoolean() ? "yes" : "**no**").append(" | ").append(f.getValue().path("residuals").asInt()).append(" |\n"));
        r.path("missingFamilies").forEach(m -> b.append("\nFamily not run: ").append(m.asText()).append('.'));
        for (String section : List.of("findings", "errors")) {
            if (!r.path(section).isEmpty()) {
                b.append("\n## ").append(Character.toUpperCase(section.charAt(0))).append(section.substring(1)).append("\n\n");
                r.path(section).forEach(f -> b.append("- **").append(f.path("family").asText()).append("** ").append(f.path("probe").asText()).append(" (")
                        .append(f.path("outcome").asText()).append("): ").append(f.path("detail").asText().replace('\n', ' ')).append('\n'));
            }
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
        System.exit(r.path("pass").asBoolean() ? 0 : 1);
    }
}
