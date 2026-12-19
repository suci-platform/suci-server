// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** The bulk loader refuses a graph IRI in Sūci's reserved space, as the writer does, and loads nothing under it. */
class BulkLoaderReservedTest {

    @Test
    void aReservedGraphIriIsRefused() throws Exception {
        Path dir = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "loader-reserved");
        try (LoaderDb db = LoaderDb.create()) {
            Path f = dir.resolve("r.nq");
            Files.writeString(f, "<http://ex.org/a> <http://ex.org/p> <http://ex.org/b> <urn:suci:graph:default> .\n", StandardCharsets.UTF_8);
            Exception e = assertThrows(Exception.class, () -> new BulkLoader(db.source(), LoadOptions.defaults().workers(1)).load(f));
            boolean named = false;
            for (Throwable t = e; t != null; t = t.getCause()) {
                named |= t.getMessage() != null && t.getMessage().contains("are reserved");
            }
            assertTrue(named, "refused for the reserved prefix: " + e);
            assertEquals(0, db.count("SELECT count(*) FROM rdf_graphs WHERE iri LIKE 'urn:suci:graph:%'"));
        } finally {
            try (var w = Files.walk(dir)) {
                w.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }
}
