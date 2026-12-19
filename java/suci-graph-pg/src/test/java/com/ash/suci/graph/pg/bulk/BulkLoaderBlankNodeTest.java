// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.model.TermIds;
import com.ash.suci.graph.pg.BlankNodes;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import com.ash.suci.query.SparqlParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Blank nodes and graph names as the bulk loader stores them: a label means something only inside its file and its graph, stored the
 * way the transactional writer stores it, and every graph's IRI is a term, so the same data loaded or written answers the same.
 */
class BulkLoaderBlankNodeTest {

    static final String EX = "http://example.org/";
    static final Instant LATER = Instant.parse("2100-01-01T00:00:00Z");
    static final String NODE = "ou=W,o=Bank";
    static final GraphScope ALL = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")), List.of(), LATER, LATER), LATER,
            "loader", null);
    static Path dir;

    @BeforeAll
    static void scratch() throws IOException {
        dir = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "loader-bnode");
    }

    @AfterAll
    static void clean() throws IOException {
        try (var w = Files.walk(dir)) {
            w.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    static LoadOptions options() {
        return LoadOptions.defaults().workers(2).ltreePath(CallNumber.parse(NODE).ltree());
    }

    static List<String> select(LoaderDb db, String sparql) {
        List<String> out = new ArrayList<>();
        try (Solutions s = new PgGraphReader(db.source()).select(SparqlParser.parse(sparql).plan(), ALL, QueryLimits.DEFAULT)) {
            while (s.hasNext()) {
                Map<String, String> row = new TreeMap<>();
                s.next().forEach((k, v) -> row.put(k, v instanceof Term.BlankNode ? "_:b" : v.toString()));
                out.add(row.toString());
            }
        }
        out.sort(String::compareTo);
        return out;
    }

    static String row(String k1, Term v1, String k2, Term v2) {
        return new TreeMap<>(Map.of(k1, v1.toString(), k2, v2.toString())).toString();
    }

    static final String CITIES = "PREFIX ex: <" + EX + "> SELECT ?x ?c WHERE { ?x ex:addr ?a . ?a ex:city ?c }";

    @Test
    void twoFilesReusingALabelInOneGraphAreTwoNodes() throws Exception {
        Path a = dir.resolve("a.nq");
        Path b = dir.resolve("b.nq");
        Files.writeString(a, "<" + EX + "x> <" + EX + "addr> _:b0 <urn:kg:one> .\n");
        Files.writeString(b, "_:b0 <" + EX + "city> \"Oslo\" <urn:kg:one> .\n");
        try (LoaderDb db = LoaderDb.create()) {
            new BulkLoader(db.source(), options()).load(a);
            new BulkLoader(db.source(), options()).load(b);
            assertEquals(List.of(), select(db, CITIES), "a's _:b0 is not b's");
            assertEquals(2, db.count("SELECT count(DISTINCT lexical) FROM rdf_terms WHERE kind = " + TermIds.BLANK));
            // the same file again names the same nodes: nothing is added
            assertEquals(0, new BulkLoader(db.source(), options()).load(a).quadsAdded());
        }
    }

    @Test
    void twoGraphsReusingALabelInOneFileAreTwoNodesWithTheWritersPrefix() throws Exception {
        Path f = dir.resolve("two-graphs.nq");
        Files.writeString(f, "<" + EX + "x> <" + EX + "addr> _:b0 <urn:kg:one> .\n_:b0 <" + EX + "city> \"Oslo\" <urn:kg:two> .\n"
                + "<" + EX + "y> <" + EX + "addr> _:b1 <urn:kg:one> .\n_:b1 <" + EX + "city> \"Bergen\" <urn:kg:one> .\n");
        try (LoaderDb db = LoaderDb.create()) {
            new BulkLoader(db.source(), options()).load(f);
            assertEquals(List.of(row("c", Term.Literal.of("Bergen"), "x", new Term.Iri(EX + "y"))), select(db, CITIES),
                    "only the join inside one graph and one file");
            String tag = BulkLoader.fileTag(f);
            for (String g : List.of("urn:kg:one", "urn:kg:two")) {
                assertEquals(1, db.count("SELECT count(*) FROM rdf_terms WHERE kind = " + TermIds.BLANK + " AND lexical = '"
                        + BlankNodes.scoped(BlankNodes.prefix(g), tag + "b0") + "'"), "stored behind " + g + "'s prefix, as the writer does");
            }
        }
    }

    @Test
    void everyLoadedGraphNameIsATermAndGraphBindsIt() throws Exception {
        Path f = dir.resolve("names.nq");
        Files.writeString(f, "<" + EX + "x> <" + EX + "p> \"1\" <urn:kg:named> .\n<" + EX + "y> <" + EX + "p> \"2\" .\n");
        try (LoaderDb db = LoaderDb.create()) {
            new BulkLoader(db.source(), options()).load(f);
            for (String g : List.of("urn:kg:named", "urn:kg:default")) {
                assertEquals(1, db.count("SELECT count(*) FROM rdf_terms WHERE term_hash = decode('"
                        + java.util.HexFormat.of().formatHex(TermIds.hash(new Term.Iri(g))) + "', 'hex')"), g + " is in the dictionary");
            }
            assertEquals(List.of(row("g", new Term.Iri("urn:kg:default"), "s", new Term.Iri(EX + "y")),
                    row("g", new Term.Iri("urn:kg:named"), "s", new Term.Iri(EX + "x"))),
                    select(db, "SELECT ?g ?s WHERE { GRAPH ?g { ?s <" + EX + "p> ?o } }"));
        }
    }

    @Test
    void anEditionGraphIsNeverLoadedInto() throws Exception {
        Path f = dir.resolve("edition.nq");
        Files.writeString(f, "<" + EX + "x> <" + EX + "p> \"1\" <urn:dn:somewhere@1> .\n");
        try (LoaderDb db = LoaderDb.create()) {
            // an Edition graph row, its card left out (foreign keys off for this one statement)
            db.run("SET session_replication_role = replica; INSERT INTO rdf_graphs (iri, tier, card_id) VALUES ('urn:dn:somewhere@1', 'EDITION', "
                    + "gen_random_uuid())");
            IOException e = assertThrows(IOException.class, () -> new BulkLoader(db.source(), options()).load(f));
            assertTrue(e.getMessage().contains("EDITION"), e.getMessage());
            assertEquals(0, db.count("SELECT count(*) FROM rdf_quads"));
        }
    }

    @Test
    void loadedAndWrittenDataAnswerTheSame() throws Exception {
        Path f = dir.resolve("same.nq");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            String g = "urn:kg:s" + (i % 3);
            sb.append("<").append(EX).append("e").append(i).append("> <").append(EX).append("addr> _:a").append(i % 7).append(" <").append(g).append("> .\n");
            sb.append("_:a").append(i % 7).append(" <").append(EX).append("city> \"c").append(i % 5).append("\" <").append(g).append("> .\n");
            sb.append("<").append(EX).append("e").append(i).append("> <").append(EX).append("n> \"").append(i)
                    .append("\"^^<http://www.w3.org/2001/XMLSchema#integer> <").append(g).append("> .\n");
        }
        Files.writeString(f, sb.toString());
        try (LoaderDb loaded = LoaderDb.create(); LoaderDb written = LoaderDb.create()) {
            new BulkLoader(loaded.source(), options()).load(f);
            writeWithTheWriter(written, f);
            for (String q : List.of(CITIES,
                    "SELECT ?g ?x ?c WHERE { GRAPH ?g { ?x <" + EX + "addr> ?a . ?a <" + EX + "city> ?c } }",
                    "SELECT ?g ?a WHERE { GRAPH ?g { ?a <" + EX + "city> \"c1\" } }",
                    "SELECT ?x ?n WHERE { ?x <" + EX + "n> ?n FILTER(?n > 30) }",
                    "SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s ?p ?o } }")) {
                List<String> a = select(loaded, q);
                assertFalse(a.isEmpty(), q);
                assertEquals(select(written, q), a, q);
            }
        }
    }

    /** The same statements through PgTransactionalWriter, one CreateGraph per graph, its labels exactly as RIOT reads them from the file. */
    static void writeWithTheWriter(LoaderDb db, Path file) throws Exception {
        Map<String, List<Quad>> byGraph = new TreeMap<>();
        org.apache.jena.riot.RDFParser.create().source(file).lang(org.apache.jena.riot.Lang.NQUADS)
                .labelToNode(org.apache.jena.riot.lang.LabelToNode.createUseLabelEncoded()).build()
                .parse(new org.apache.jena.riot.system.StreamRDFBase() {
                    @Override
                    public void quad(org.apache.jena.sparql.core.Quad q) {
                        Term.Iri g = new Term.Iri(q.getGraph().getURI());
                        byGraph.computeIfAbsent(g.value(), k -> new ArrayList<>()).add(new Quad(g, term(q.getSubject()),
                                new Term.Iri(q.getPredicate().getURI()), term(q.getObject())));
                    }
                });
        PgTransactionalWriter writer = new PgTransactionalWriter(db.source());
        try (Connection c = db.source().getConnection()) {
            c.setAutoCommit(false);
            List<GraphChange> changes = new ArrayList<>();
            for (Map.Entry<String, List<Quad>> e : byGraph.entrySet()) {
                Term.Iri g = new Term.Iri(e.getKey());
                PgTransactionalWriter.place(c, g, GraphTier.DOMAIN, CallNumber.parse(NODE));
                changes.add(new GraphChange.CreateGraph("load:" + g.value(), g, GraphTier.DOMAIN, e.getValue()));
            }
            writer.apply(c, changes);
            c.commit();
        }
    }

    static Term term(org.apache.jena.graph.Node n) {
        if (n.isURI()) {
            return new Term.Iri(n.getURI());
        }
        if (n.isBlank()) {
            return new Term.BlankNode(n.getBlankNodeLabel());
        }
        return n.getLiteralLanguage().isEmpty() ? new Term.Literal(n.getLiteralLexicalForm(), new Term.Iri(n.getLiteralDatatypeURI()), null)
                : new Term.Literal(n.getLiteralLexicalForm(), new Term.Iri(n.getLiteralDatatypeURI()), n.getLiteralLanguage());
    }
}
