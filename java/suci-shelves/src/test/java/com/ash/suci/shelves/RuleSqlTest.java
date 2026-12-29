// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import static com.ash.suci.shelves.ShelfWorld.A;
import static com.ash.suci.shelves.ShelfWorld.B;
import static com.ash.suci.shelves.ShelfWorld.C;
import static com.ash.suci.shelves.ShelfWorld.P1;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Each atom of the rule language, compiled by RuleSql and run over every card, against what the cards hold. */
class RuleSqlTest {

    static ShelfTestDatabase db;
    static ShelfWorld w;
    static UUID a1, b1, c1, p1, sealed;
    static final Map<UUID, String> NAMES = new HashMap<>();
    static final String ONTO = "https://e.org/onto", CLS = "https://e.org/onto#Policy", SUB = "https://e.org/onto#CreditPolicy";

    @BeforeAll
    static void build() throws SQLException {
        db = ShelfTestDatabase.create();
        w = new ShelfWorld(db.ds);
        a1 = w.card(A, 1, "{\"doc_type\":\"policy\",\"pages\":12,\"region\":\"EU-west\",\"flag\":true}", "PUBLIC", false);
        b1 = w.card(B, 1, "{\"doc_type\":\"memo\",\"pages\":3,\"region\":\"US\"}", "INTERNAL", false);
        c1 = w.card(C, 1, "{}", "CONFIDENTIAL", false);
        p1 = w.card(P1, 1, "{\"doc_type\":\"policy\"}", "PUBLIC", false);
        sealed = w.card(C, 2, "{\"doc_type\":\"policy\"}", "PUBLIC", true);
        NAMES.putAll(Map.of(a1, "a1", b1, "b1", c1, "c1", p1, "p1", sealed, "sealed"));
        w.exec("INSERT INTO facts (card_id, tier, ordinal, kind, concept_iri, value, value_text, currency, span_ref, extractor) VALUES "
                + "('" + a1 + "', 1, 1, 'AMOUNT', 'https://e.org/onto#limit', 5000, '5,000', 'USD', 'char=0,1', 't1'), "
                + "('" + b1 + "', 2, 1, 'AMOUNT', 'https://e.org/onto#limit', 50, '50', 'EUR', 'char=0,1', 't2'), "
                + "('" + c1 + "', 3, 1, 'AMOUNT', 'https://e.org/onto#limit', 9000, '9,000', 'USD', 'char=0,1', 'llm')");
        w.exec("INSERT INTO saga_steps (card_id, step, node_id, detail) VALUES ('" + a1 + "', 'validate', 'n', "
                + "'{\"conforms\": true, \"ontologies\": [{\"ontologyIri\": \"" + ONTO + "\", \"versionIri\": \"" + ONTO + "/1\"}]}'), "
                + "('" + b1 + "', 'validate', 'n', '{\"conforms\": false, \"ontologies\": [{\"ontologyIri\": \"" + ONTO + "\"}]}')");
        // a1's Edition graph says it is a CreditPolicy; p1's says nothing of the kind
        w.exec("INSERT INTO rdf_terms (term_id, kind, lexical, term_hash) VALUES "
                + "(11, 1, 'http://www.w3.org/1999/02/22-rdf-syntax-ns#type', decode('" + RuleSql.hash("http://www.w3.org/1999/02/22-rdf-syntax-ns#type") + "', 'hex')), "
                + "(12, 1, '" + SUB + "', decode('" + RuleSql.hash(SUB) + "', 'hex')), (13, 1, 'urn:doc', decode('" + RuleSql.hash("urn:doc") + "', 'hex'))");
        w.exec("INSERT INTO rdf_graphs (iri, tier, card_id, ltree_path) VALUES ('urn:dn:a1', 'EDITION', '" + a1 + "', '" + A.ltree() + "')");
        w.exec("INSERT INTO rdf_quads (g, s, p, o) SELECT graph_id, 13, 11, 12 FROM rdf_graphs WHERE iri = 'urn:dn:a1'");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static Set<String> matching(String json) throws SQLException {
        ShelfRule r = ShelfRule.parse(json);
        Map<CallNumber, UUID> ids = new HashMap<>();
        r = ShelfRule.mapNodes(r, n -> {
            try {
                return new ShelfRule.NodeRef(n.callNumber(), ids.computeIfAbsent(n.callNumber(), cn -> {
                    try {
                        return w.nodeId(cn);
                    } catch (SQLException e) {
                        throw new IllegalStateException(e);
                    }
                }));
            } catch (RuntimeException e) {
                throw e;
            }
        });
        RuleSql.Compiled k = RuleSql.compile(r, (c, p) -> c.equals(CLS) ? new TypeExpander.Expansion(Set.of(CLS, SUB), Set.of(ONTO + "/1"))
                : new TypeExpander.Expansion(Set.of(), Set.of()), List.of());
        Set<String> out = new TreeSet<>();
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT cc.card_id FROM catalog_cards cc WHERE " + k.sql("cc"))) {
            k.bind(ps, 1);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(NAMES.get(rs.getObject(1, UUID.class)));
                }
            }
        }
        return out;
    }

    static String and(String... atoms) {
        return "{\"and\":[{\"under\":[\"o=Bank\"]}," + String.join(",", atoms) + "]}";
    }

    static String meta(String op, String value) {
        return "{\"meta\":{\"source\":\"collected\",\"key\":\"" + (op.equals("lt") || op.equals("gt") ? "pages" : "doc_type") + "\",\"op\":\"" + op + "\""
                + (value == null ? "" : ",\"value\":" + value) + "}}";
    }

    @Test
    void underFollowsTheDirectory() throws SQLException {
        assertEquals(Set.of("a1", "b1", "c1", "sealed"), matching("{\"under\":[\"ou=Risk,o=Bank\"]}"));
        assertEquals(Set.of("a1", "p1"), matching("{\"under\":[\"cn=A,ou=Credit,ou=Risk,o=Bank\",\"ou=Ops,o=Bank\"]}"));
    }

    @Test
    void metaOnTheCardsOwnJson() throws SQLException {
        assertEquals(Set.of("a1", "p1", "sealed"), matching(and(meta("eq", "\"policy\""))));
        assertEquals(Set.of("a1", "b1", "p1", "sealed"), matching(and(meta("in", "[\"policy\",\"memo\"]"))));
        assertEquals(Set.of("a1", "b1", "p1", "sealed"), matching(and(meta("exists", null))));
        assertEquals(Set.of("a1", "p1", "sealed"), matching(and(meta("prefix", "\"pol\""))));
        assertEquals(Set.of("b1"), matching(and(meta("lt", "10"))));
        assertEquals(Set.of("a1"), matching(and(meta("gt", "10"))));
        assertEquals(Set.of("a1"), matching(and("{\"meta\":{\"source\":\"collected\",\"key\":\"region\",\"op\":\"lt\",\"value\":\"F\"}}")));
        assertEquals(Set.of("a1"), matching(and("{\"meta\":{\"source\":\"collected\",\"key\":\"flag\",\"op\":\"eq\",\"value\":true}}")));
        assertEquals(Set.of("a1"), matching(and("{\"meta\":{\"source\":\"collected\",\"key\":\"pages\",\"op\":\"eq\",\"value\":12.0}}")));
    }

    @Test
    void anEnvelopeEditionsExtractedKeysNeverMatch() throws SQLException {
        assertEquals(Set.of("a1", "p1"), matching(and("{\"meta\":{\"source\":\"extracted\",\"key\":\"doc_type\",\"op\":\"eq\",\"value\":\"policy\"}}")));
    }

    @Test
    void notIsExactWhereAKeyIsMissing() throws SQLException {
        assertEquals(Set.of("c1", "p1", "sealed"), matching(and("{\"not\":" + meta("lt", "100") + "}")), "no pages: lt is false, so not is true");
    }

    @Test
    void classificationFactsTypeValidationAndTime() throws SQLException {
        assertEquals(Set.of("a1", "p1", "sealed"), matching(and("{\"classification\":[\"PUBLIC\"]}")));
        assertEquals(Set.of("a1"), matching(and("{\"fact\":{\"concept\":\"https://e.org/onto#limit\",\"currency\":\"USD\",\"op\":\"gt\",\"value\":100}}")));
        assertEquals(Set.of("a1", "b1"), matching(and("{\"fact\":{\"kind\":\"AMOUNT\",\"op\":\"exists\"}}")), "Tier 3 facts are not read");
        assertEquals(Set.of("b1"), matching(and("{\"fact\":{\"op\":\"in\",\"value\":[50,7]}}")));
        assertEquals(Set.of("a1"), matching(and("{\"type\":\"" + CLS + "\"}")), "a subclass, expanded when compiled");
        assertEquals(Set.of("a1"), matching(and("{\"validatedAgainst\":\"" + ONTO + "\"}")), "only a validation that conformed");
        assertEquals(Set.of("a1"), matching(and("{\"validatedAgainst\":\"" + ONTO + "/1\"}")));
        assertEquals(Set.of(), matching(and("{\"effectiveBetween\":{\"to\":\"2000-01-01T00:00:00Z\"}}")));
        assertEquals(Set.of("a1", "b1", "c1", "p1", "sealed"), matching(and("{\"effectiveBetween\":{\"from\":\"2000-01-01T00:00:00Z\"}}")));
        assertEquals(Set.of("b1", "c1", "p1", "sealed"), matching(and("{\"or\":[{\"not\":{\"type\":\"" + CLS + "\"}},{\"classification\":[\"NONE\"]}]}")));
    }
}
