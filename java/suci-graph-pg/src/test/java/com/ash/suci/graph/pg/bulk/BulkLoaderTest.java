// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.model.TermIds;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.apache.jena.graph.Node;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.lang.LabelToNode;
import org.apache.jena.riot.system.StreamRDFBase;
import org.apache.jena.sparql.core.Quad;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The bulk loader against a real PostgreSQL: both modes, the indexes as declared, collisions, duplicates, failures, and the same answers as row-by-row writes. */
class BulkLoaderTest {

    static Path dir;

    @BeforeAll
    static void scratch() throws IOException {
        dir = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "loader-test");
    }

    @AfterAll
    static void clean() throws IOException {
        try (var w = Files.walk(dir)) {
            w.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    private static Path file(String name, long quads, long seed) throws IOException {
        Path f = dir.resolve(name);
        NQuadsGen.write(f, quads, seed, 5, 3000, 2000);
        return f;
    }

    @Test
    void rebuildLoadGivesTheSameStoreAsRowByRowWritesAndKeepsTheDeclaredIndexes() throws Exception {
        Path f = file("a.nq", 40_000, 1);
        try (LoaderDb bulk = LoaderDb.create(); LoaderDb rows = LoaderDb.create()) {
            Set<String> declared = indexDefs(bulk);
            assertEquals(6, declared.size(), "three term-first orders, the current statements, and two scope-first orders (Sprint 10)");
            long epoch = bulk.count("SELECT epoch FROM cache_epochs WHERE cache_name = 'graph-bulk'");
            LoadReport r = new BulkLoader(bulk.source(), LoadOptions.defaults().rebuild(true).workers(4).indexWorkers(4)).load(f);
            assertEquals(epoch + 1, bulk.count("SELECT epoch FROM cache_epochs WHERE cache_name = 'graph-bulk'"),
                    "a load writes no outbox rows, so it moves graph-bulk (the Graph Lens rebuilds)");
            assertEquals(40_000, r.quadsRead());
            assertFalse(r.secondPass(), "no collision: one pass");
            assertEquals(declared, indexDefs(bulk), "the parent indexes are exactly as the schema file declares them");
            assertEquals(6 * 16, bulk.count("SELECT count(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid WHERE i.indisvalid "
                    + "AND c.relname ~ '^rdf_quads_p[0-9]{2}_'"), "every partition has all six indexes, valid");
            assertEquals(0, bulk.count("SELECT count(*) FROM pg_index WHERE NOT indisvalid"));
            assertEquals(5, bulk.count("SELECT count(*) FROM rdf_graphs"));

            writeRowByRow(rows, f);
            assertEquals(rows.count("SELECT count(*) FROM rdf_quads"), bulk.count("SELECT count(*) FROM rdf_quads"));
            assertEquals(rows.count("SELECT count(*) FROM rdf_terms"), bulk.count("SELECT count(*) FROM rdf_terms"));
            assertEquals(quadsByHash(rows), quadsByHash(bulk), "every statement, by the hashes of its terms and its graph IRI");
            assertEquals(termsByHash(rows), termsByHash(bulk));
            // and the indexes answer: a lookup by subject through the loaded store
            long s = TermIds.id(new com.ash.suci.graph.model.Term.Iri("http://example.org/e/7"));
            assertEquals(rows.count("SELECT count(*) FROM rdf_quads WHERE s = " + s), bulk.count("SELECT count(*) FROM rdf_quads WHERE s = " + s));
        }
    }

    @Test
    void repeatedStatementsInTheFileAreStoredOnce() throws Exception {
        Path f = dir.resolve("dup.nq");
        String line = "<http://example.org/a> <http://example.org/p> \"x\" <urn:kg:d> .\n";
        Files.writeString(f, line.repeat(5) + "<http://example.org/a> <http://example.org/p> \"y\" <urn:kg:d> .\n");
        try (LoaderDb db = LoaderDb.create()) {
            LoadReport r = new BulkLoader(db.source(), LoadOptions.defaults().rebuild(true).workers(1)).load(f);
            assertEquals(6, r.quadsRead());
            assertEquals(2, r.quadsAdded());
            assertEquals(2, db.count("SELECT count(*) FROM rdf_quads"));
            assertEquals(0, db.count("SELECT count(*) FROM pg_index WHERE NOT indisvalid"));
            LoadReport inc = new BulkLoader(db.source(), LoadOptions.defaults().workers(1)).load(f);
            assertEquals(0, inc.quadsAdded(), "incremental: nothing new");
            assertEquals(2, db.count("SELECT count(*) FROM rdf_quads"));
        }
    }

    @Test
    void anIncrementalLoadAddsToANonEmptyStoreAndAnswersLikeRowByRowWrites() throws Exception {
        Path first = file("i1.nq", 20_000, 11);
        Path second = file("i2.nq", 6_000, 12);      // overlaps the first in entities, values and some statements
        try (LoaderDb bulk = LoaderDb.create(); LoaderDb rows = LoaderDb.create()) {
            new BulkLoader(bulk.source(), LoadOptions.defaults().rebuild(true).workers(3).indexWorkers(3)).load(first);
            Set<String> indexes = indexDefs(bulk);
            LoadReport r = new BulkLoader(bulk.source(), LoadOptions.defaults().workers(3)).load(second);
            assertEquals(6_000, r.quadsRead());
            assertTrue(r.quadsAdded() > 0 && r.quadsAdded() <= 6_000);
            assertEquals(indexes, indexDefs(bulk), "the live indexes were not touched");
            writeRowByRow(rows, first);
            writeRowByRow(rows, second);
            assertEquals(quadsByHash(rows), quadsByHash(bulk));
            assertEquals(termsByHash(rows), termsByHash(bulk));
            // loading the same file again changes nothing
            LoadReport again = new BulkLoader(bulk.source(), LoadOptions.defaults().workers(3)).load(second);
            assertEquals(0, again.quadsAdded());
            assertEquals(0, again.termsAdded());
        }
    }

    @Test
    void aRebuildIsRefusedOnAStoreThatHasStatements() throws Exception {
        Path f = file("r.nq", 500, 3);
        try (LoaderDb db = LoaderDb.create()) {
            new BulkLoader(db.source(), LoadOptions.defaults().workers(2)).load(f);
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> new BulkLoader(db.source(), LoadOptions.defaults().rebuild(true)).load(f));
            assertTrue(e.getMessage().contains("empty store"));
            assertEquals(6, indexDefs(db).size(), "refusing changed nothing");
        }
    }

    @Test
    void aBrokenFileLeavesAnEmptyStoreWithItsIndexesBack() throws Exception {
        Path f = dir.resolve("bad.nq");
        Files.writeString(f, "<http://example.org/a> <http://example.org/p> \"x\" <urn:kg:d> .\nthis is not n-quads\n");
        try (LoaderDb db = LoaderDb.create()) {
            Set<String> declared = indexDefs(db);
            assertThrows(IOException.class, () -> new BulkLoader(db.source(), LoadOptions.defaults().rebuild(true).workers(1)).load(f));
            assertEquals(0, db.count("SELECT count(*) FROM rdf_quads"));
            assertEquals(declared, indexDefs(db));
            assertEquals(0, db.count("SELECT count(*) FROM pg_class WHERE relname LIKE 'loader\\_%'"), "the staging tables are gone");
        }
    }

    @Test
    void anInjectedIdCollisionIsRemappedForTheTermAndForADatatypeAndStaysStable() throws Exception {
        Path f = dir.resolve("col.nq");
        Files.writeString(f, "<http://example.org/e/7> <http://example.org/p> \"v\"^^<http://example.org/dt/odd> <urn:kg:c> .\n"
                + "<http://example.org/e/8> <http://example.org/p> <http://example.org/e/7> <urn:kg:c> .\n"
                + "<http://example.org/e/9> <http://example.org/p> \"plain\" <urn:kg:c> .\n");
        String subj = "http://example.org/e/7";
        String dt = "http://example.org/dt/odd";
        try (LoaderDb db = LoaderDb.create()) {
            // two other terms squat on the ids the newcomers compute
            for (String iri : List.of(subj, dt)) {
                var t = new com.ash.suci.graph.model.Term.Iri(iri);
                byte[] squatter = new byte[16];
                new SecureRandom().nextBytes(squatter);
                try (Connection c = db.source().getConnection(); PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO rdf_terms (term_id, kind, lexical, term_hash) VALUES (?, 1, ?, ?)")) {
                    ps.setLong(1, TermIds.id(t));
                    ps.setString(2, "urn:squatter:" + iri);
                    ps.setBytes(3, squatter);
                    ps.executeUpdate();
                }
            }
            LoadReport r = new BulkLoader(db.source(), LoadOptions.defaults().rebuild(true).workers(2)).load(f);
            assertTrue(r.secondPass());
            assertEquals(2, r.collisionsRemapped());
            long s = idByHash(db, subj);
            long d = idByHash(db, dt);
            assertTrue(s < 0 && d < 0, "both took ids from the collision sequence: " + s + ", " + d);
            assertEquals(2, db.count("SELECT count(*) FROM rdf_terms WHERE lexical LIKE 'urn:squatter:%' AND term_id >= 0"), "the holders keep their ids");
            assertEquals(2, db.count("SELECT count(*) FROM rdf_quads WHERE s = " + s + " OR o = " + s), "statements use the remapped id");
            assertEquals(d, db.count("SELECT datatype_id FROM rdf_terms WHERE lexical = 'v' AND kind = 3"), "the literal's datatype id was remapped too");
            assertEquals(3, db.count("SELECT count(*) FROM rdf_quads"));
            // a second load of the same data finds the terms by hash and writes nothing new
            LoadReport again = new BulkLoader(db.source(), LoadOptions.defaults().workers(2)).load(f);
            assertEquals(0, again.quadsAdded());
            assertEquals(0, again.termsAdded());
            assertEquals(s, idByHash(db, subj));
            assertEquals(3, db.count("SELECT count(*) FROM rdf_quads"));
            assertEquals(0, db.count("SELECT count(*) FROM rdf_terms WHERE term_id < 0 AND term_id NOT IN (" + s + ", " + d + ")"));
        }
    }

    // ---- helpers -------------------------------------------------------------------------------------------------------------

    private static Set<String> indexDefs(LoaderDb db) throws SQLException {
        Set<String> out = new TreeSet<>();
        try (Connection c = db.source().getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'suci' AND tablename = 'rdf_quads'")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    private static long idByHash(LoaderDb db, String iri) throws SQLException {
        byte[] h = TermIds.hash(new com.ash.suci.graph.model.Term.Iri(iri));
        try (Connection c = db.source().getConnection(); PreparedStatement ps = c.prepareStatement("SELECT term_id FROM rdf_terms WHERE term_hash = ?")) {
            ps.setBytes(1, h);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), iri + " is in the dictionary");
                return rs.getLong(1);
            }
        }
    }

    private static Set<String> quadsByHash(LoaderDb db) throws SQLException {
        Set<String> out = new TreeSet<>();
        try (Connection c = db.source().getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT g.iri, encode(s.term_hash, 'hex'), encode(p.term_hash, 'hex'), encode(o.term_hash, 'hex') FROM rdf_quads q "
                        + "JOIN rdf_graphs g ON g.graph_id = q.g JOIN rdf_terms s ON s.term_id = q.s JOIN rdf_terms p ON p.term_id = q.p "
                        + "JOIN rdf_terms o ON o.term_id = q.o WHERE q.tx_to IS NULL")) {
            while (rs.next()) {
                out.add(rs.getString(1) + ' ' + rs.getString(2) + ' ' + rs.getString(3) + ' ' + rs.getString(4));
            }
        }
        return out;
    }

    private static Set<String> termsByHash(LoaderDb db) throws SQLException {
        Set<String> out = new TreeSet<>();
        try (Connection c = db.source().getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT encode(t.term_hash, 'hex'), t.kind, t.lexical, coalesce(encode(d.term_hash, 'hex'), ''), coalesce(t.lang, '') "
                        + "FROM rdf_terms t LEFT JOIN rdf_terms d ON d.term_id = t.datatype_id")) {
            while (rs.next()) {
                out.add(rs.getString(1) + '|' + rs.getInt(2) + '|' + rs.getString(3) + '|' + rs.getString(4) + '|' + rs.getString(5));
            }
        }
        return out;
    }

    /** The slow, obvious write path: one term and one statement at a time, ids from TermIds, graph rows by IRI. */
    static void writeRowByRow(LoaderDb db, Path file) throws Exception {
        List<Quad> quads = new ArrayList<>();
        RDFParser.create().source(file).lang(Lang.NQUADS).labelToNode(LabelToNode.createUseLabelEncoded()).build().parse(new StreamRDFBase() {
            @Override
            public void quad(Quad q) {
                quads.add(q);
            }
        });
        try (Connection c = db.source().getConnection();
                PreparedStatement term = c.prepareStatement("INSERT INTO rdf_terms (term_id, kind, lexical, datatype_id, lang, term_hash) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING");
                PreparedStatement graph = c.prepareStatement("INSERT INTO rdf_graphs (iri, tier) VALUES (?, 'DOMAIN') ON CONFLICT (iri) DO UPDATE SET iri = EXCLUDED.iri RETURNING graph_id");
                PreparedStatement quad = c.prepareStatement("INSERT INTO rdf_quads (g, s, p, o) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING")) {
            c.setAutoCommit(false);
            String tag = BulkLoader.fileTag(file);
            for (Quad q : quads) {
                graph.setString(1, q.getGraph().getURI());
                long g;
                try (ResultSet rs = graph.executeQuery()) {
                    rs.next();
                    g = rs.getLong(1);
                }
                put(term, q.getGraph());                                     // a graph's name is a term
                String prefix = com.ash.suci.graph.pg.BlankNodes.prefix(q.getGraph().getURI());
                quad.setLong(1, g);
                quad.setLong(2, put(term, scoped(prefix, tag, q.getSubject())));
                quad.setLong(3, put(term, q.getPredicate()));
                quad.setLong(4, put(term, scoped(prefix, tag, q.getObject())));
                quad.executeUpdate();
            }
            c.commit();
        }
    }

    /** A blank node as the loader stores it: behind the file's tag and the graph's prefix. */
    private static Node scoped(String prefix, String tag, Node n) {
        return n.isBlank() ? org.apache.jena.graph.NodeFactory.createBlankNode(com.ash.suci.graph.pg.BlankNodes.scoped(prefix, tag + n.getBlankNodeLabel())) : n;
    }

    private static long put(PreparedStatement term, Node n) throws SQLException {
        byte kind;
        String lex;
        String dt = null;
        String lang = null;
        if (n.isURI()) {
            kind = TermIds.IRI;
            lex = n.getURI();
        } else if (n.isBlank()) {
            kind = TermIds.BLANK;
            lex = n.getBlankNodeLabel();
        } else {
            kind = TermIds.LITERAL;
            lex = n.getLiteralLexicalForm();
            dt = n.getLiteralDatatypeURI();
            lang = n.getLiteralLanguage().isEmpty() ? null : n.getLiteralLanguage();
        }
        Long dtId = dt == null ? null : put(term, org.apache.jena.graph.NodeFactory.createURI(dt));
        var key = TermIds.keyOf(TermIds.canonical(kind, lex, dt, lang));
        term.setLong(1, key.id());
        term.setInt(2, kind);
        term.setString(3, lex);
        if (dtId == null) {
            term.setNull(4, java.sql.Types.BIGINT);
        } else {
            term.setLong(4, dtId);
        }
        term.setString(5, lang == null ? null : lang.toLowerCase(java.util.Locale.ROOT));
        term.setBytes(6, key.hash());
        term.executeUpdate();
        return key.id();
    }
}
