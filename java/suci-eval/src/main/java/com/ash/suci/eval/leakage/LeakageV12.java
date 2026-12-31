// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.leakage;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Leakage v12 (S18 contract §7, ruling 9): v11 with one family more, {@code pilot}, and its planted control. S18 opens no new door to content,
 * so v11's families stand unchanged and run again into this result; the {@code pilot} family adds: a demo account against an installation
 * where {@code suci.demo} is off, and the production profile with it on; no published password answers, and {@code sign-ins.txt} owner-only
 * with its content in no log, audit line or page; every tour page, as each of the people, with no title, count or name outside that person's
 * scope; the kit's manifest and logs with no passage text; {@code pilot remove} leaving no database, folder or child; and the planted leak, a
 * tour stop that fetches as the wrong person, which the suite must catch ({@code planted-tour}).
 *
 * <p>The rules are v11's ({@link LeakageV11}, rules 1 to 8, the named controls of rule 6 included), joined by the same code. A one-sided SHARED
 * probe is named in LIMITS as {@code leakage-v12:<key>} or, since the timing family is v11's, {@code leakage-v11:<key>}. The verdict file is
 * {@link #VERDICT}, one word, read by the scripts and by {@code R3Gate} and nothing else. {@code java com.ash.suci.eval.leakage.LeakageV12 <dir>
 * [LIMITS.md]} joins the parts again and exits 0 pass, 1 fail, 2 not run, 3 shared, 4 void.
 *
 * <p>How the parts arrive: {@code leakage-v12.sh} runs v11's classes and the pilot class with {@code SUCI_LEAKAGE_V12_DIR} set. Each v11 class
 * writes its part to v11's folder as always and, while v12 is {@link #active()}, the same part to v12's folder and joins v12 again; the pilot
 * class writes to v12's folder only. Whichever class ends last, the v12 result is joined from every part.
 */
public final class LeakageV12 {

    /** v11's families and {@code pilot}. */
    public static final List<String> FAMILIES = families();

    /** v11's named controls and the pilot's planted tour stop. */
    public static final Map<String, List<String>> CONTROLS = controls();

    public static final String RESULT = "leakage-v12.json";
    public static final String MARKDOWN = "leakage-v12.md";
    public static final String VERDICT = "leakage-v12.verdict";
    public static final String LIMITS_TAG = "leakage-v12:";

    static final LeakageV11.Spec SPEC = new LeakageV11.Spec("v12", FAMILIES, CONTROLS, RESULT, MARKDOWN, VERDICT, List.of(LIMITS_TAG,
            LeakageV11.LIMITS_TAG), "Leakage suite v12");

    private LeakageV12() {
    }

    private static List<String> families() {
        List<String> f = new ArrayList<>(LeakageV11.FAMILIES);
        f.add("pilot");
        return List.copyOf(f);
    }

    private static Map<String, List<String>> controls() {
        Map<String, List<String>> m = new LinkedHashMap<>(LeakageV11.CONTROLS);
        m.put("pilot", List.of("planted-tour"));
        return java.util.Collections.unmodifiableMap(m);
    }

    /** Where v12's parts and result go: {@code suci.leakage.v12.dir}, else {@code SUCI_LEAKAGE_V12_DIR}, else {@code target/leakage-v12}. */
    public static Path dir() {
        return LeakageV11.dirOf("suci.leakage.v12.dir", "SUCI_LEAKAGE_V12_DIR", "target/leakage-v12");
    }

    /** Whether this run is a v12 run: {@code suci.leakage.v12.dir} or {@code SUCI_LEAKAGE_V12_DIR} is set (the v12 script sets it). */
    public static boolean active() {
        String prop = System.getProperty("suci.leakage.v12.dir");
        String env = System.getenv("SUCI_LEAKAGE_V12_DIR");
        return prop != null && !prop.isBlank() || env != null && !env.isBlank();
    }

    /** The LIMITS file: {@code suci.leakage.v12.limits}, else {@code SUCI_LEAKAGE_V12_LIMITS}, else the nearest {@code docs/LIMITS.md}. */
    public static Path limits() {
        return LeakageV11.limitsOf("suci.leakage.v12.limits", "SUCI_LEAKAGE_V12_LIMITS");
    }

    /** Writes one part to v12's folder (the format is v11's). */
    public static void writePart(Path dir, String part, List<LeakageV11.Probe> probes, List<LeakageV11.Residual> residuals,
            List<LeakageV11.Residual> measurements) {
        LeakageV11.writePart(dir, part, probes, residuals, measurements);
    }

    public static JsonNode join(Path dir) {
        return join(dir, limits());
    }

    /** Joins every part in {@code dir} into {@link #RESULT}, {@link #MARKDOWN} and {@link #VERDICT} by v11's rules; returns the result. */
    public static JsonNode join(Path dir, Path limits) {
        return LeakageV11.join(dir, limits, SPEC);
    }

    public static String markdown(JsonNode r) {
        return LeakageV11.markdown(r, SPEC);
    }

    public static int status(String verdict) {
        return LeakageV11.status(verdict);
    }

    public static void main(String[] args) {
        Path dir = args.length > 0 ? Path.of(args[0]) : dir();
        Path limits = args.length > 1 ? Path.of(args[1]) : limits();
        JsonNode r = join(dir, limits);
        System.out.println(markdown(r));
        System.exit(status(r.path("verdict").asText()));
    }
}
