// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.query.SparqlParser;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The conformance kit for property paths (Sprint 9): the first part's data with one more graph of chains, cycles and a class tree, each
 * case answered by Jena in memory and by the PostgreSQL provider, which must agree (as multisets: a sequence and an alternative keep
 * duplicates, a repeat does not). Chains here are at most {@code MAX_PATH_DEPTH} steps long, the provider's cap.
 */
class PgPathConformanceTest {

    static final String DATA = PgSparqlConformanceTest.DATA + """
            GRAPH <urn:kg:g6> {
              ex:n1 ex:next ex:n2 . ex:n2 ex:next ex:n3 . ex:n3 ex:next ex:n4 . ex:n4 ex:next ex:n5 . ex:n5 ex:next ex:n6 .
              ex:n6 ex:next ex:n7 . ex:n7 ex:next ex:n8 . ex:n8 ex:next ex:n9 .
              ex:n3 ex:alt ex:n7 . ex:n5 ex:back ex:n2 .
              ex:r1 ex:loop ex:r2 . ex:r2 ex:loop ex:r3 . ex:r3 ex:loop ex:r1 . ex:r1 ex:loop ex:r1 .
              ex:acme ex:partOf ex:holding . ex:holding ex:partOf ex:group . ex:globex ex:partOf ex:group . ex:holding ex:name "Holding" .
              ex:Bank rdfs:subClassOf ex:FinancialInstitution . ex:FinancialInstitution rdfs:subClassOf ex:Org .
              ex:Insurance rdfs:subClassOf ex:FinancialInstitution .
              ex:bob ex:knows ex:eve .
            }
            """;

    static final Map<String, String> CASES = new LinkedHashMap<>();

    static {
        String[][] c = {
            {"one or more", "SELECT ?x WHERE { ex:n1 ex:next+ ?x }"},
            {"zero or more", "SELECT ?x WHERE { ex:n1 ex:next* ?x }"},
            {"zero or one", "SELECT ?x WHERE { ex:n1 ex:next? ?x }"},
            {"to a constant", "SELECT ?x WHERE { ?x ex:next+ ex:n5 }"},
            {"zero or more to a constant", "SELECT ?x WHERE { ?x ex:next* ex:n5 }"},
            {"both ends constant, reached", "SELECT * WHERE { ex:n1 ex:next+ ex:n9 }"},
            {"both ends constant, not reached", "SELECT * WHERE { ex:n9 ex:next+ ex:n1 }"},
            {"zero steps to itself", "SELECT * WHERE { ex:n4 ex:next* ex:n4 }"},
            {"zero steps from an unknown node", "SELECT ?x WHERE { ex:nowhere ex:next* ?x }"},
            {"zero or one from an unknown node", "SELECT ?x WHERE { ex:nowhere ex:next? ?x }"},
            {"one or more from an unknown node", "SELECT ?x WHERE { ex:nowhere ex:next+ ?x }"},
            {"unknown predicate repeated", "SELECT ?x WHERE { ex:n1 ex:nope* ?x }"},
            {"unknown predicate to an unknown node", "SELECT ?x WHERE { ?x ex:nope* ex:nowhere }"},
            {"both ends unbound", "SELECT ?x ?y WHERE { ?x ex:next+ ?y }"},
            {"cycle", "SELECT ?x WHERE { ex:r1 ex:loop+ ?x }"},
            {"back to itself", "SELECT ?x WHERE { ?x ex:loop+ ?x }"},
            {"self loop zero or more", "SELECT ?x WHERE { ex:r1 ex:loop* ?x }"},
            {"inverse", "SELECT ?x WHERE { ex:n3 ^ex:next ?x }"},
            {"inverse unbound", "SELECT ?x ?y WHERE { ?x ^ex:knows ?y }"},
            {"inverse repeated", "SELECT ?x WHERE { ex:n5 (^ex:next)+ ?x }"},
            {"repeat inverted", "SELECT ?x WHERE { ex:n5 ^(ex:next+) ?x }"},
            {"sequence", "SELECT ?x ?y WHERE { ?x ex:knows/ex:knows ?y }"},
            {"sequence to a literal", "SELECT ?n WHERE { ex:alice ex:knows/ex:name ?n }"},
            {"sequence of three", "SELECT ?x WHERE { ex:n1 ex:next/ex:next/ex:next ?x }"},
            {"sequence unbound to a literal", "SELECT ?x ?n WHERE { ?x ex:knows/ex:name ?n }"},
            {"alternative", "SELECT ?x WHERE { ex:alice (ex:knows|ex:worksFor) ?x }"},
            {"alternative keeps duplicates", "SELECT ?x WHERE { ex:n3 (ex:next|ex:alt|ex:next) ?x }"},
            {"alternative unbound", "SELECT ?x ?y WHERE { ?x (ex:worksFor|ex:partOf) ?y }"},
            {"alternative repeated", "SELECT ?x WHERE { ex:n1 (ex:next|ex:alt)+ ?x }"},
            {"alternative with a back edge", "SELECT ?x WHERE { ex:n1 (ex:next|ex:back)+ ?x }"},
            {"sequence then repeat", "SELECT ?p ?o WHERE { ?p ex:worksFor/ex:partOf* ?o }"},
            {"repeat then sequence", "SELECT ?x ?n WHERE { ?x ex:partOf*/ex:name ?n }"},
            {"class closure", "SELECT ?c WHERE { ex:Bank rdfs:subClassOf* ?c }"},
            {"class closure upwards", "SELECT ?c WHERE { ?c rdfs:subClassOf+ ex:Org }"},
            {"sector and its classes", "SELECT ?s ?c WHERE { ?s ex:sector/rdfs:subClassOf* ?c }"},
            {"joined with a pattern", "SELECT ?s ?x WHERE { ?s a ex:Person . ?s ex:knows+ ?x }"},
            {"zero or more after a pattern", "SELECT ?s ?x WHERE { ?s a ex:Person . ?s ex:knows* ?x }"},
            {"zero or more into a pattern's object", "SELECT ?x ?o WHERE { ?o a ex:Org . ?x ex:partOf* ?o }"},
            {"zero or more between two patterns", "SELECT ?x ?y WHERE { ?x ex:worksFor ?z . ?z ex:partOf* ?y . ?y ex:name ?n }"},
            {"in a named graph", "SELECT ?x WHERE { GRAPH <urn:kg:g6> { ex:n1 ex:next+ ?x } }"},
            {"in a graph without the edges", "SELECT ?x WHERE { GRAPH <urn:kg:g1> { ex:n1 ex:next+ ?x } }"},
            {"zero steps in a graph without the edges", "SELECT ?x WHERE { GRAPH <urn:kg:g1> { ex:n1 ex:next* ?x } }"},
            {"in an unknown graph", "SELECT ?x WHERE { GRAPH <urn:kg:none> { ex:n1 ex:next* ?x } }"},
            {"with a graph variable", "SELECT ?g ?x WHERE { GRAPH ?g { ex:alice ex:knows+ ?x } }"},
            {"zero steps in every graph", "SELECT ?g ?x WHERE { GRAPH ?g { ex:alice ex:knows? ?x } }"},
            {"graph variable, both ends unbound", "SELECT ?g ?x ?y WHERE { GRAPH ?g { ?x ex:knows/ex:knows ?y } }"},
            {"graph variable, to a constant", "SELECT ?g ?x WHERE { GRAPH ?g { ?x ex:knows+ ex:carol } }"},
            {"across graphs in the union", "SELECT ?x WHERE { ex:dave ex:knows+ ?x }"},
            {"in an optional", "SELECT ?s ?x WHERE { ?s a ex:Org OPTIONAL { ?s ex:partOf+ ?x } }"},
            {"in a union", "SELECT ?x WHERE { { ex:n1 ex:next? ?x } UNION { ex:r1 ex:loop ?x } }"},
            {"filtered", "SELECT ?x WHERE { ex:n1 ex:next+ ?x FILTER(?x != ex:n5) }"},
            {"distinct ends of a sequence", "SELECT DISTINCT ?y WHERE { ?x ex:knows/ex:knows ?y }"},
            {"ordered", "SELECT ?x WHERE { ex:n1 ex:next* ?x } ORDER BY ?x"},
            {"limited#size", "SELECT ?x WHERE { ex:n1 ex:next+ ?x } LIMIT 3"},
            // SELECT * would show Jena's own hidden variables of a sequence, so the end is selected by name
            {"eight steps", "SELECT ?x WHERE { ex:n1 ex:next/ex:next/ex:next/ex:next/ex:next/ex:next/ex:next/ex:next ?x }"},
            {"repeat of a repeat", "SELECT ?x WHERE { ex:n1 (ex:next+)* ?x }"},
            {"optional of a repeat", "SELECT ?x WHERE { ex:n2 (ex:next+)? ?x }"},
            {"repeat of a sequence", "SELECT ?x WHERE { ex:n1 (ex:next/ex:next)+ ?x }"},
            {"repeat of a sequence with an optional step", "SELECT ?x WHERE { ex:n1 (ex:next/ex:next?)+ ?x }"},
            {"optional step then a link", "SELECT ?x WHERE { ex:n2 ex:next?/ex:alt ?x }"},
            {"zero or more then a link, from a constant", "SELECT ?n WHERE { ex:alice ex:knows*/ex:name ?n }"},
            {"two optional steps", "SELECT ?x WHERE { ex:n1 ex:next?/ex:next? ?x }"},
            {"to itself after a pattern", "SELECT ?x WHERE { ?x a ex:Person . ?x ex:knows+ ?x }"},
            {"to a literal", "SELECT ?x WHERE { ?x ex:knows*/ex:age 25 }"},
            {"inverse of a sequence", "SELECT ?x WHERE { ex:group ^(ex:worksFor/ex:partOf+) ?x }"},
            {"inverse inside a sequence", "SELECT ?x ?y WHERE { ?x ex:knows/^ex:knows ?y }"},
            {"bound after the path", "SELECT ?x ?n WHERE { ex:n1 ex:next+ ?x . ?x ex:alt ?n }"},
            {"values into a path", "SELECT ?s ?x WHERE { VALUES ?s { ex:n7 ex:r2 ex:zed } ?s (ex:next|ex:loop)* ?x }"},
            {"literal start", "SELECT ?x WHERE { \"Alice\" ex:knows* ?x }"},
        };
        for (String[] x : c) {
            if (CASES.put(x[0], x[1]) != null) {
                throw new IllegalStateException("two cases named " + x[0]);
            }
        }
    }

    static final String[][] ASKS = {
        {"ASK { ex:n1 ex:next+ ex:n9 }", "true"},
        {"ASK { ex:n9 ex:next* ex:n1 }", "false"},
        {"ASK { ex:r1 ex:loop+ ex:r1 }", "true"},
        {"ASK { ex:r1 ex:loop+ ex:n1 }", "false"},
        {"ASK { GRAPH <urn:kg:none> { ex:a ex:p* ex:a } }", "false"},
        {"ASK { ex:n4 ex:next* ex:n4 }", "true"},
    };

    static GraphTestDatabase db;
    static PgGraphReader reader;
    static Oracle oracle;
    static GraphScope scope;

    @BeforeAll
    static void load() throws Exception {
        db = GraphTestDatabase.create();
        List<Quad> quads = Oracle.trig(DATA);
        oracle = new Oracle(quads);
        Map<Term.Iri, List<Quad>> byGraph = new LinkedHashMap<>();
        quads.forEach(q -> byGraph.computeIfAbsent(q.graph(), k -> new ArrayList<>()).add(q));
        PgTransactionalWriter w = new PgTransactionalWriter(db.ds);
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            for (Map.Entry<Term.Iri, List<Quad>> e : byGraph.entrySet()) {
                String node = e.getKey().value().endsWith("g4") ? "ou=Other,o=Bank" : "ou=Data,o=Bank";
                GraphTestDatabase.domainKg(c, e.getKey().value().substring("urn:kg:".length()), CallNumber.parse(node));
                PgTransactionalWriter.place(c, e.getKey(), GraphTier.DOMAIN, CallNumber.parse(node));
                w.apply(c, List.of(new GraphChange.CreateGraph("load-" + e.getKey().value(), e.getKey(), GraphTier.DOMAIN, e.getValue())));
            }
            c.commit();
        }
        reader = new PgGraphReader(db.ds);
        Instant later = Instant.now().plus(Duration.ofDays(1));
        scope = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")), List.of(), later, later), later, "tester", null);
    }

    @AfterAll
    static void drop() throws Exception {
        if (db != null) {
            db.close();
        }
    }

    static Stream<Arguments> cases() {
        return CASES.entrySet().stream().map(e -> Arguments.of(e.getKey(), e.getValue()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void sameAnswerAsJena(String name, String query) {
        String q = PgSparqlConformanceTest.PREFIXES + query;
        List<Map<String, Term>> expected = oracle.select(q);
        List<Map<String, Term>> actual = Oracle.rows(reader.select(SparqlParser.parse(q).plan(), scope, new QueryLimits(10_000, Duration.ofSeconds(30))));
        if (name.endsWith("#size")) {
            assertEquals(expected.size(), actual.size(), "rows");
            return;
        }
        boolean ordered = query.contains("ORDER BY");
        assertEquals(Oracle.normal(expected, !ordered), Oracle.normal(actual, !ordered));
    }

    static Stream<Arguments> asks() {
        return Stream.of(ASKS).map(a -> Arguments.of(a[0], Boolean.parseBoolean(a[1])));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("asks")
    void askAgreesWithJena(String query, boolean expected) {
        String q = PgSparqlConformanceTest.PREFIXES + query;
        assertEquals(expected, oracle.ask(q), "the oracle");
        assertEquals(expected, reader.ask(SparqlParser.parse(q).plan(), scope, QueryLimits.DEFAULT));
    }

    @Test
    void theKitHasAtLeastAHundredAndSixtyCasesWithPaths() {
        int all = PgSparqlConformanceTest.CASES.size() + PgSparqlConformanceTest.ASKS.length + CASES.size() + ASKS.length;
        assertTrue(all >= 160, "cases: " + all);
        assertTrue(CASES.size() + ASKS.length >= 60, "path cases: " + (CASES.size() + ASKS.length));
    }
}
