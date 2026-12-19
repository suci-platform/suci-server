// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The bulk loader writes reference data only: a graph named as an Edition's slice ({@code urn:kg:<slug>/<card id>}) is refused (Sprint 9). */
class BulkLoaderSliceTest {

    static Path dir;

    @BeforeAll
    static void scratch() throws IOException {
        dir = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "loader-slice");
    }

    @AfterAll
    static void clean() throws IOException {
        try (var w = Files.walk(dir)) {
            w.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    @Test
    void aGraphNamedAsAnEditionsSliceIsNeverLoadedInto() throws Exception {
        Path f = dir.resolve("slice.nq");
        String slice = "urn:kg:fibo/" + UUID.randomUUID();
        Files.writeString(f, "<http://example.org/x> <http://example.org/p> \"1\" <" + slice + "> .\n");
        try (LoaderDb db = LoaderDb.create()) {
            Exception e = assertThrows(Exception.class, () -> new BulkLoader(db.source(), LoadOptions.defaults().workers(1)).load(f));
            StringBuilder all = new StringBuilder();
            for (Throwable t = e; t != null; t = t.getCause()) {
                all.append(t).append('\n');
            }
            assertTrue(all.toString().contains("is an Edition's slice"), all.toString());
            assertEquals(0, db.count("SELECT count(*) FROM rdf_graphs WHERE iri = '" + slice + "'"));
            assertEquals(0, db.count("SELECT count(*) FROM rdf_quads"));
        }
    }
}
