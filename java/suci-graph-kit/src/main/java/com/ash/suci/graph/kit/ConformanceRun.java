// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.query.SparqlParser;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What both parts of the kit share: loading a store from TriG, and comparing one case's answer with the oracle's. */
final class ConformanceRun {

    static final QueryLimits LIMITS = new QueryLimits(10_000, Duration.ofSeconds(30));

    private ConformanceRun() {
    }

    static Map<Term.Iri, List<Quad>> byGraph(List<Quad> quads) {
        Map<Term.Iri, List<Quad>> out = new LinkedHashMap<>();
        quads.forEach(q -> out.computeIfAbsent(q.graph(), k -> new ArrayList<>()).add(q));
        return out;
    }

    static void sameAnswer(Oracle oracle, KitStore store, String name, String query, boolean ordered) {
        String q = KitCases.PREFIXES + query;
        List<Map<String, Term>> expected = oracle.select(q);
        List<Map<String, Term>> actual = Oracle.rows(store.reader().select(SparqlParser.parse(q).plan(), store.scope(), LIMITS));
        if (name.endsWith("#size")) {
            assertEquals(expected.size(), actual.size(), "rows");
            return;
        }
        assertEquals(Oracle.normal(expected, !ordered), Oracle.normal(actual, !ordered));
    }

    static void sameAsk(Oracle oracle, KitStore store, String query, boolean expected) {
        String q = KitCases.PREFIXES + query;
        assertEquals(expected, oracle.ask(q), "the oracle");
        assertEquals(expected, store.reader().ask(SparqlParser.parse(q).plan(), store.scope(), QueryLimits.DEFAULT));
    }
}
