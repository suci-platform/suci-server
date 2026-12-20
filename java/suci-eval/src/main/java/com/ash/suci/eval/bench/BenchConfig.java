// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.bench;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The scale and the places of one benchmark run. {@link #large()} is the contract's target (10M vertices, about 40M quads, 100k Edition
 * graphs and their slices, 1,000 Wings); {@link #small()} is what the build runs as a test.
 *
 * @param vertices     distinct entity IRIs the statements draw from
 * @param quads        statements to load (spread over the Edition graphs and their Domain KG slices)
 * @param editions     Editions (cards); each has a graph, and every third has a Domain KG slice as well
 * @param wings        Wings under the one Library; each has {@code stacksPerWing} Stacks, and Volumes are spread so a Volume holds about two Editions
 * @param principals   distinct random readers (a whole-installation reader, or one to a hundred Wings, some with a denied Stack)
 * @param probes       traversals per hop depth, each from a root inside a random Wing the reader holds
 * @param factsCards   Editions that get fact rows (ten each)
 * @param publishes    Editions published after the Lens is built, to time publish-to-Lens lag
 * @param epochTrials  epoch bumps timed across the three nodes
 * @param gatewayCalls Tier 3 calls timed against the local stub (the same number again as replays)
 * @param workers      bulk-loader parse workers
 * @param indexWorkers bulk-loader index workers
 * @param poolSize     connections in the benchmark's pool (the loader needs two per worker)
 * @param lensMaxMb    the Lens's memory ceiling for this run
 * @param minFreeGb    the disk guard: the run stops when free space falls below this
 * @param readBudgetSec  the most time each read measurement (one hop depth, or the paths) may take; it stops probing then and reports what it has
 * @param adminUrl     the PostgreSQL server (a JDBC URL to any database on it); the run makes a database of its own and drops it
 * @param scratch      where the N-Quads file lives; deleted at the end
 * @param out          the JSON results file (null: print only)
 */
public record BenchConfig(long vertices, long quads, int editions, int wings, int stacksPerWing, int principals, int probes, int factsCards, int publishes,
        int epochTrials, int gatewayCalls, int workers, int indexWorkers, int poolSize, long lensMaxMb, int minFreeGb, int readBudgetSec, String adminUrl, String user,
        String password, String scratch, String out, long seed) {

    public static BenchConfig large() {
        return new BenchConfig(10_000_000L, 40_000_000L, 100_000, 1_000, 5, 200, 200, 20_000, 30, 200, 300, 8, 8, 24, 12_288, 40, 900,
                System.getenv().getOrDefault("SUCI_TEST_DB_URL", "jdbc:postgresql://localhost:55432/postgres"),
                System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"), System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "t"),
                System.getProperty("user.home") + "/suci-bench-scratch/s10-bench", null, 42);
    }

    /** What the build runs: seconds, not minutes. */
    public static BenchConfig small() {
        String[] kv = {"vertices", "30000", "quads", "60000", "editions", "300", "wings", "6", "stacks-per-wing", "2", "principals", "12", "probes", "12",
            "facts-cards", "100", "publishes", "5", "epoch-trials", "10", "gateway-calls", "10", "workers", "2", "index-workers", "2", "pool", "12",
            "lens-max-mb", "512", "min-free-gb", "5", "read-budget-sec", "60"};
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return large().with(m);
    }

    /** The same with the named settings changed ({@code --vertices 1000000} on the command line gives {@code vertices=1000000}). */
    public BenchConfig with(Map<String, String> a) {
        return new BenchConfig(lng(a, "vertices", vertices), lng(a, "quads", quads), (int) lng(a, "editions", editions), (int) lng(a, "wings", wings),
                (int) lng(a, "stacks-per-wing", stacksPerWing), (int) lng(a, "principals", principals), (int) lng(a, "probes", probes),
                (int) lng(a, "facts-cards", factsCards), (int) lng(a, "publishes", publishes), (int) lng(a, "epoch-trials", epochTrials),
                (int) lng(a, "gateway-calls", gatewayCalls), (int) lng(a, "workers", workers), (int) lng(a, "index-workers", indexWorkers),
                (int) lng(a, "pool", poolSize), lng(a, "lens-max-mb", lensMaxMb), (int) lng(a, "min-free-gb", minFreeGb), (int) lng(a, "read-budget-sec", readBudgetSec), a.getOrDefault("db-url", adminUrl),
                a.getOrDefault("db-user", user), a.getOrDefault("db-password", password), a.getOrDefault("scratch", scratch), a.getOrDefault("out", out),
                lng(a, "seed", seed));
    }

    private static long lng(Map<String, String> a, String k, long dflt) {
        String v = a.get(k);
        return v == null ? dflt : Long.parseLong(v.replace("_", ""));
    }

    int volumes() {
        int per = (int) Math.max(1, Math.ceil(editions / (2.0 * wings * stacksPerWing)));
        return wings * stacksPerWing * per;
    }

    Map<String, Object> asMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("vertices", vertices);
        m.put("quads", quads);
        m.put("editions", editions);
        m.put("wings", wings);
        m.put("stacksPerWing", stacksPerWing);
        m.put("volumes", volumes());
        m.put("principals", principals);
        m.put("probesPerDepth", probes);
        m.put("factsCards", factsCards);
        m.put("publishes", publishes);
        m.put("epochTrials", epochTrials);
        m.put("gatewayCalls", gatewayCalls);
        m.put("loaderWorkers", workers);
        m.put("loaderIndexWorkers", indexWorkers);
        m.put("readBudgetSec", readBudgetSec);
        m.put("lensMaxMb", lensMaxMb);
        m.put("seed", seed);
        return m;
    }
}
