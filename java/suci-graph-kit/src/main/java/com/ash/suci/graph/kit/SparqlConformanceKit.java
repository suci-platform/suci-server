// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.kit;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.model.Quad;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The conformance kit's first part (Sprint 12: a module of its own, parameterised by the store): each SPARQL case runs on Jena in memory
 * (the oracle) and on the store under test over the same data, and the answers must be equal: as multisets, and in order where the query
 * orders them. Blank nodes compare as anonymous.
 *
 * <p>A provider's test extends this class and says how to load its store ({@link #open}); the PostgreSQL provider's
 * {@code PgSparqlConformanceTest} runs it unchanged, and an external store runs it through the server's scoped reader. One store is loaded per
 * test class.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class SparqlConformanceKit {

    private Oracle oracle;
    /** The oracle over the Shelf's graphs only ({@link KitCases#SHELF_GRAPHS}). */
    private Oracle shelfOracle;
    private KitStore store;

    /** Loads the store under test with these graphs and returns its reader and a scope admitting them all. */
    protected abstract KitStore open(java.util.Map<com.ash.suci.graph.model.Term.Iri, List<Quad>> graphs) throws Exception;

    @BeforeAll
    void load() throws Exception {
        List<Quad> quads = Oracle.trig(KitCases.DATA);
        oracle = new Oracle(quads);
        shelfOracle = new Oracle(quads.stream().filter(q -> KitCases.SHELF_GRAPHS.contains(q.graph().value())).toList());
        store = open(ConformanceRun.byGraph(quads));
    }

    @AfterAll
    void drop() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    Stream<Arguments> cases() {
        return KitCases.CASES.entrySet().stream().map(e -> Arguments.of(e.getKey(), e.getValue()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void sameAnswerAsJena(String name, String query) {
        ConformanceRun.sameAnswer(oracle, store, name, query, query.contains("ORDER BY") && !query.contains("{ SELECT"));
    }

    /**
     * Sprint 13 (Tier C): through a Shelf scope a store answers exactly as the oracle over the Shelf's member graphs, so no pattern, join,
     * OPTIONAL, UNION, path or GRAPH clause reaches a graph the reader may read elsewhere but not on the Shelf.
     */
    @ParameterizedTest(name = "shelf: {0}")
    @MethodSource("cases")
    void throughAShelfTheSameAnswerAsJenaOverItsMembers(String name, String query) {
        org.junit.jupiter.api.Assumptions.assumeTrue(store.shelf() != null, "this store gives no Shelf scope");
        ConformanceRun.sameAnswer(shelfOracle, new KitStore(store.reader(), store.shelf(), null), name, query,
                query.contains("ORDER BY") && !query.contains("{ SELECT"));
    }

    Stream<Arguments> asks() {
        return Stream.of(KitCases.ASKS).map(a -> Arguments.of(a[0], Boolean.parseBoolean(a[1])));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("asks")
    void askAgreesWithJena(String query, boolean expected) {
        ConformanceRun.sameAsk(oracle, store, query, expected);
    }

    @Test
    void thereAreAtLeastAHundredCases() {
        assertTrue(KitCases.CASES.size() + KitCases.ASKS.length >= 100, "cases: " + (KitCases.CASES.size() + KitCases.ASKS.length));
    }
}
