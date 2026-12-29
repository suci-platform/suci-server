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
 * The conformance kit for property paths (Sprint 9; a module of its own since Sprint 12): the first part's data with one more graph of
 * chains, cycles and a class tree, each case answered by Jena in memory and by the store under test, which must agree (as multisets: a
 * sequence and an alternative keep duplicates, a repeat does not).
 *
 * <p>For a store that answers paths over the union of a scope (the PostgreSQL provider). A store given graphs answers paths only inside
 * {@code GRAPH} with a named graph (the scope rewriter's rule), which {@code ScopeRewriterConformanceTest} covers.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class PathConformanceKit {

    private Oracle oracle;
    private KitStore store;

    /** Loads the store under test with these graphs and returns its reader and a scope admitting them all. */
    protected abstract KitStore open(java.util.Map<com.ash.suci.graph.model.Term.Iri, List<Quad>> graphs) throws Exception;

    @BeforeAll
    void load() throws Exception {
        List<Quad> quads = Oracle.trig(KitCases.PATH_DATA);
        oracle = new Oracle(quads);
        store = open(ConformanceRun.byGraph(quads));
    }

    @AfterAll
    void drop() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    Stream<Arguments> cases() {
        return KitCases.PATH_CASES.entrySet().stream().map(e -> Arguments.of(e.getKey(), e.getValue()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void sameAnswerAsJena(String name, String query) {
        ConformanceRun.sameAnswer(oracle, store, name, query, query.contains("ORDER BY"));
    }

    Stream<Arguments> asks() {
        return Stream.of(KitCases.PATH_ASKS).map(a -> Arguments.of(a[0], Boolean.parseBoolean(a[1])));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("asks")
    void askAgreesWithJena(String query, boolean expected) {
        ConformanceRun.sameAsk(oracle, store, query, expected);
    }

    @Test
    void theKitHasAtLeastAHundredAndSixtyCasesWithPaths() {
        int all = KitCases.CASES.size() + KitCases.ASKS.length + KitCases.PATH_CASES.size() + KitCases.PATH_ASKS.length;
        assertTrue(all >= 160, "cases: " + all);
        assertTrue(KitCases.PATH_CASES.size() + KitCases.PATH_ASKS.length >= 60, "path cases: " + (KitCases.PATH_CASES.size() + KitCases.PATH_ASKS.length));
    }
}
