// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.model.TermIds;
import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.apache.jena.graph.Node;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.lang.LabelToNode;
import org.apache.jena.riot.system.StreamRDFBase;
import org.apache.jena.sparql.core.Quad;
import org.junit.jupiter.api.Test;

/**
 * The rate: a generated N-Quads file (200,000 statements in an ordinary build; SUCI_LOADER_QUADS=10000000 for the measured figure in docs/LIMITS.md) loaded in rebuild mode, timed phase
 * by phase. The target in the contract is 500,000 statements a second end to end; the test does not fail on the rate (it depends on
 * the machine and on what else runs on it) but writes it to target/loader-rate.txt and prints it. The file lives in TMPDIR and is deleted.
 */
class BulkLoaderScaleTest {

    @Test
    void aTenMillionQuadFileLoadsInRebuildModeAndTheRateIsRecorded() throws Exception {
        long quads = Long.parseLong(System.getenv().getOrDefault("SUCI_LOADER_QUADS", "200000"));
        Path tmp = Path.of(System.getenv().getOrDefault("TMPDIR", System.getProperty("java.io.tmpdir")));
        Path dir = Files.createTempDirectory(tmp, "loader-scale");
        Path f = dir.resolve("bench.nq");
        try (LoaderDb db = LoaderDb.create()) {
            long g0 = System.nanoTime();
            NQuadsGen.write(f, quads, 42, 200, 2_500_000, 1_000_000);
            double genSeconds = (System.nanoTime() - g0) / 1e9;
            LoadReport r = new BulkLoader(db.source(), LoadOptions.defaults().rebuild(true).workers(8)).load(f);
            String text = String.format("file %,d bytes, generated in %.0fs%n%s%n", Files.size(f), genSeconds, r);
            System.out.println(text);
            Files.writeString(Path.of("target", "loader-rate.txt"), text);

            assertEquals(quads, r.quadsRead());
            assertTrue(r.quadsAdded() > quads * 0.99, "the generator repeats few statements: " + r.quadsAdded());
            assertEquals(r.quadsAdded(), db.count("SELECT count(*) FROM rdf_quads"));
            assertEquals(200, db.count("SELECT count(*) FROM rdf_graphs"));
            assertEquals(0, db.count("SELECT count(*) FROM pg_index WHERE NOT indisvalid"));
            assertEquals(6 * 16, db.count("SELECT count(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid WHERE c.relname ~ '^rdf_quads_p[0-9]{2}_'"));

            // a sample of the file's statements, each found through the loaded store by the hashes of its terms
            int checked = 0;
            String tag = BulkLoader.fileTag(f);
            try (BufferedReader in = Files.newBufferedReader(f); Connection c = db.source().getConnection();
                    PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM rdf_quads q JOIN rdf_graphs g ON g.graph_id = q.g "
                            + "JOIN rdf_terms s ON s.term_id = q.s JOIN rdf_terms p ON p.term_id = q.p JOIN rdf_terms o ON o.term_id = q.o "
                            + "WHERE g.iri = ? AND s.term_hash = ? AND p.term_hash = ? AND o.term_hash = ?")) {
                String line;
                long n = 0;
                while ((line = in.readLine()) != null && checked < 300) {
                    if (n++ % 31_337 != 0) {
                        continue;
                    }
                    Quad[] one = new Quad[1];
                    RDFParser.create().fromString(line).lang(Lang.NQUADS).labelToNode(LabelToNode.createUseLabelEncoded()).build().parse(new StreamRDFBase() {
                        @Override
                        public void quad(Quad q) {
                            one[0] = q;
                        }
                    });
                    ps.setString(1, one[0].getGraph().getURI());
                    String scope = com.ash.suci.graph.pg.BlankNodes.prefix(one[0].getGraph().getURI());
                    ps.setBytes(2, hash(one[0].getSubject(), scope, tag));
                    ps.setBytes(3, hash(one[0].getPredicate(), scope, tag));
                    ps.setBytes(4, hash(one[0].getObject(), scope, tag));
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        assertEquals(1, rs.getInt(1), line);
                    }
                    checked++;
                }
            }
            assertTrue(checked >= Math.min(300, quads / 31_337), "sampled " + checked);
        } finally {
            Files.deleteIfExists(f);
            Files.deleteIfExists(dir);
        }
    }

    /** A term's hash as stored; a blank node's label behind the file's tag and its graph's prefix. */
    private static byte[] hash(Node n, String scope, String tag) {
        byte[] canon = n.isURI() ? TermIds.canonical(TermIds.IRI, n.getURI(), null, null)
                : n.isBlank() ? TermIds.canonical(TermIds.BLANK, com.ash.suci.graph.pg.BlankNodes.scoped(scope, tag + n.getBlankNodeLabel()), null, null)
                : TermIds.canonical(TermIds.LITERAL, n.getLiteralLexicalForm(), n.getLiteralDatatypeURI(),
                        n.getLiteralLanguage().isEmpty() ? null : n.getLiteralLanguage());
        return TermIds.keyOf(canon).hash();
    }
}
