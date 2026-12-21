// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** A worker that fails in the middle of a COPY, on pooled connections: the load reports the error, and the pool stays usable. */
class BulkLoaderFailureTest {

    @Test
    void aFailureMidCopyIsReportedAndDoesNotHang() throws Exception {
        Path dir = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "loader-failure");
        try (LoaderDb db = LoaderDb.create()) {
            Path f = dir.resolve("bad.nq");
            Files.writeString(f, "<http://ex.org/a> <http://ex.org/p> <http://ex.org/b> <urn:kg:d> .\nthis is not a statement\n",
                    StandardCharsets.UTF_8);
            HikariConfig cfg = new HikariConfig();
            cfg.setDataSource(db.source());
            cfg.setMaximumPoolSize(6);
            try (HikariDataSource pool = new HikariDataSource(cfg)) {
                Exception e = assertTimeoutPreemptively(Duration.ofSeconds(30),
                        () -> assertThrows(Exception.class, () -> new BulkLoader(pool, LoadOptions.defaults().workers(1)).load(f)));
                assertTrue(e.getMessage().contains("the N-Quads file has a problem"), "the cause is reported: " + e);
                assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections(), "every connection went back to the pool");
            }
            assertEquals(0, db.count("SELECT count(*) FROM rdf_quads"));
        } finally {
            try (var w = Files.walk(dir)) {
                w.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }
}
