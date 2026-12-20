// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * {@code suci-eval bench} at a small scale, so the build covers it: every phase runs, the Lens answers the way SQL does, and the database
 * and the scratch folder are gone afterwards. The large run is {@code suci-eval/bin/bench.sh}, not part of the build.
 */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class BenchTest {

    @Test
    @SuppressWarnings("unchecked")
    void smallRunMeasuresEverythingAndCleansUp() throws Exception {
        Path scratch = Path.of("target", "bench-scratch").toAbsolutePath();
        Path out = Path.of("target", "bench-small.json").toAbsolutePath();
        BenchConfig cfg = BenchConfig.small().with(Map.of("scratch", scratch.toString(), "out", out.toString()));
        Map<String, Object> r = Bench.run(cfg);

        Map<String, Object> load = (Map<String, Object>) r.get("load");
        assertTrue(((Number) load.get("quadsAdded")).longValue() > 30_000, "the statements loaded: " + load);
        Map<String, Object> reads = (Map<String, Object>) r.get("reads");
        long answered = 0;
        for (String hops : new String[] {"1-hop", "2-hop", "3-hop"}) {
            Map<String, Object> m = (Map<String, Object>) reads.get(hops);
            assertEquals(0L, ((Number) m.get("lensDiffersFromSql")).longValue(), hops + " the Lens answers as SQL does: " + m);
            assertEquals(0L, ((Number) m.get("errors")).longValue(), hops + ": " + m);
            answered += ((Number) m.get("lensAnswered")).longValue();
        }
        assertTrue(answered > 0, "the Lens answered some reads");
        assertTrue(((Number) ((Map<String, Object>) reads.get("2-hop")).get("meanNodesPerAnswer")).doubleValue() > 1.0, "readers reach something");
        assertEquals(0L, ((Number) ((Map<String, Object>) r.get("epochPropagation")).get("notReceivedWithin10s")).longValue());
        assertEquals(0L, ((Number) ((Map<String, Object>) r.get("gateway")).get("notOk")).longValue());
        assertEquals(0L, ((Number) ((Map<String, Object>) r.get("gateway")).get("notReplayed")).longValue());
        assertTrue(((Number) ((Map<String, Object>) r.get("factsQuery")).get("rowsReturned")).longValue() > 0, "facts were found");
        assertTrue(Files.size(out) > 100, "the JSON results were written");
        assertFalse(Files.exists(scratch), "the scratch folder is removed");
        Files.deleteIfExists(out);
    }
}
