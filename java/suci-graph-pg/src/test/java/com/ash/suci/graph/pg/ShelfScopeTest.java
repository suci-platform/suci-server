// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.query.ScopeSql;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import com.ash.suci.query.SparqlParser;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The Shelf selector of a subtree scope (S13 §4, Tier C): the graphs of the member Editions a reader sees, and only those, narrowed further by
 * the subtrees and the tier and KG selectors. The membership itself is the catalogue's ({@code MembershipSql}, tested in suci-shelves); here it
 * is given as plain SQL over chosen cards, so the provider's part is checked on its own.
 *
 * <p>Two Volumes under Risk: Policy (Edition 1, then Edition 2 published over it) and Rules (Edition 1); one under Ops: Desk (Edition 1).
 * Policy's Edition 2 has a Domain KG slice and a mention slice; the KG has reference data of its own.
 */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class ShelfScopeTest {

    static final Instant LATER = Instant.parse("2100-01-01T00:00:00Z");
    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), OPS = CallNumber.parse("ou=Ops,o=Bank");
    static final UUID SHELF = UUID.fromString("5e1f0000-0000-4000-8000-0000000000bb");
    static GraphTestDatabase db;
    static CatalogFixture.Card policy1, policy2, rules1, desk1;
    static String alphaSlice, mentions;
    static final String ALPHA_REF = "urn:kg:alpha/reference";

    @BeforeAll
    static void build() throws SQLException {
        db = GraphTestDatabase.create(3);
        CatalogFixture fx = new CatalogFixture(db.ds);
        fx.node(BANK, NodeType.LIBRARY);
        fx.node(RISK, NodeType.WING);
        fx.node(OPS, NodeType.WING);
        fx.node(RISK.child("ou", "Docs"), NodeType.STACK);
        fx.node(OPS.child("ou", "Docs"), NodeType.STACK);
        String policy = fx.node(RISK.child("ou", "Docs").child("cn", "Policy"), NodeType.VOLUME);
        String rules = fx.node(RISK.child("ou", "Docs").child("cn", "Rules"), NodeType.VOLUME);
        String desk = fx.node(OPS.child("ou", "Docs").child("cn", "Desk"), NodeType.VOLUME);
        Instant t = Instant.parse("2026-01-01T00:00:00Z");
        policy1 = published(fx, policy, 1, t);
        policy2 = published(fx, policy, 2, t.plusSeconds(3600));
        rules1 = published(fx, rules, 1, t);
        desk1 = published(fx, desk, 1, t);
        alphaSlice = "urn:kg:alpha/" + policy2.cardId;
        mentions = "urn:kg:mentions/" + policy2.cardId;
        PgTransactionalWriter writer = new PgTransactionalWriter(db.ds);
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            GraphTestDatabase.domainKg(c, "alpha", RISK);
            for (CatalogFixture.Card card : List.of(policy1, policy2, rules1, desk1)) {
                writer.apply(c, List.of(new GraphChange.CreateGraph("e-" + card.graphIri, new Term.Iri(card.graphIri), GraphTier.EDITION,
                        List.of(stmt(card.graphIri)))));
            }
            for (String g : List.of(alphaSlice, mentions, ALPHA_REF)) {
                writer.apply(c, List.of(new GraphChange.CreateGraph("d-" + g, new Term.Iri(g), GraphTier.DOMAIN, List.of(stmt(g)))));
            }
            c.commit();
        }
    }

    static CatalogFixture.Card published(CatalogFixture fx, String volume, int version, Instant at) throws SQLException {
        CatalogFixture.Card card = fx.card(volume, version, at, null, null);
        fx.event(card, "PUBLISHED", at.plusSeconds(60));
        return card;
    }

    @AfterAll
    static void close() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static Quad stmt(String g) {
        return new Quad(new Term.Iri(g), new Term.Iri("http://ex.org/s"), new Term.Iri("http://ex.org/p"), Term.Literal.of(g));
    }

    /** A Shelf whose members, for this reader, are exactly these cards. */
    static GraphScope.Rule.Shelf members(CatalogFixture.Card... cards) {
        StringBuilder ids = new StringBuilder();
        for (CatalogFixture.Card c : cards) {
            ids.append(ids.isEmpty() ? "" : ", ").append('\'').append(c.cardId).append("'::uuid");
        }
        return new GraphScope.Rule.Shelf(SHELF, 1, ids.isEmpty() ? "SELECT NULL::uuid AS card_id, NULL::uuid AS volume_node_id WHERE FALSE"
                : "SELECT cc.card_id, cc.volume_node_id FROM catalog_cards cc WHERE cc.card_id IN (" + ids + ")");
    }

    static GraphScope.Rule.Subtrees scope(List<CallNumber> allowed, List<CallNumber> denied, GraphScope.Rule.Shelf shelf) {
        return new GraphScope.Rule.Subtrees(allowed, denied, LATER, LATER).narrowShelf(shelf);
    }

    static Set<String> admitted(GraphScope.Rule.Subtrees rule) throws SQLException {
        GraphScope scope = new GraphScope(rule, LATER, "shelf", null);
        Set<String> out = new TreeSet<>();
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT iri FROM rdf_graphs WHERE graph_id IN (" + ScopeSql.cte(scope, false) + ")")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    @Test
    void aShelfAdmitsItsMembersEditionGraphsAndTheirDomainSlicesOnly() throws SQLException {
        assertEquals(Set.of(policy2.graphIri, alphaSlice), admitted(scope(List.of(BANK), List.of(), members(policy2))),
                "no other Edition, no built-in slice unless named, no reference data");
        assertEquals(Set.of(policy2.graphIri, rules1.graphIri, alphaSlice), admitted(scope(List.of(BANK), List.of(), members(policy2, rules1))));
    }

    @Test
    void theSubtreesStillApplyBesideTheShelf() throws SQLException {
        assertEquals(Set.of(policy2.graphIri, alphaSlice), admitted(scope(List.of(BANK), List.of(OPS), members(policy2, desk1))), "a denial wins");
        assertEquals(Set.of(policy2.graphIri, alphaSlice), admitted(scope(List.of(RISK), List.of(), members(policy2, desk1))), "outside the subtrees");
        assertEquals(Set.of(desk1.graphIri), admitted(scope(List.of(OPS), List.of(), members(policy2, desk1))));
    }

    @Test
    void theTierAndKgSelectorsStillNarrow() throws SQLException {
        assertEquals(Set.of(policy2.graphIri), admitted(scope(List.of(BANK), List.of(), members(policy2)).narrowTiers(Set.of(GraphTier.EDITION))));
        assertEquals(Set.of(alphaSlice), admitted(scope(List.of(BANK), List.of(), members(policy2)).narrowTiers(Set.of(GraphTier.DOMAIN))));
        assertEquals(Set.of(policy2.graphIri, mentions), admitted(scope(List.of(BANK), List.of(), members(policy2))
                .narrowKgs(Set.of(new Term.Iri("urn:kg:mentions")))), "a built-in slice when named");
    }

    @Test
    void aPinToAnEarlierEditionIsReadAsTheMembershipSays() throws SQLException {
        // the membership admits a pin only for a reader who may read that Edition (owner decision 2); the provider reads what it is given
        assertEquals(Set.of(policy1.graphIri), admitted(scope(List.of(BANK), List.of(), members(policy1))));
    }

    @Test
    void aShelfWithNoMemberForTheReaderAdmitsNothing() throws SQLException {
        assertEquals(Set.of(), admitted(scope(List.of(BANK), List.of(), new GraphScope.Rule.Shelf(SHELF, null, null))));
        assertEquals(Set.of(), admitted(scope(List.of(BANK), List.of(), members())));
    }

    @Test
    void anExternalStoreIsGivenTheVisibleMemberGraphsOnly() {
        GraphScope.Rule.Graphs g = new PgGraphScopes(db.ds).expand(scope(List.of(BANK), List.of(OPS), members(policy2, desk1)), 2_000);
        assertEquals(Set.of(new Term.Iri(policy2.graphIri), new Term.Iri(alphaSlice)), g.graphs());
        assertEquals(Set.of(PgGraphScopes.NOTHING), new PgGraphScopes(db.ds).expand(scope(List.of(BANK), List.of(), members()), 2_000).graphs());
        GraphException tooMany = assertThrows(GraphException.class,
                () -> new PgGraphScopes(db.ds).expand(scope(List.of(BANK), List.of(), members(policy2, rules1)), 2));
        assertEquals(PgGraphScopes.TOO_MANY, tooMany.getMessage(), "the cap counts only what the reader sees of the Shelf");
    }

    @Test
    void aQueryReadsTheMembersStatementsOnly() {
        GraphScope scope = new GraphScope(scope(List.of(BANK), List.of(), members(rules1)), LATER, "shelf", null);
        Set<String> seen = new TreeSet<>();
        try (Solutions s = new PgGraphReader(db.ds).select(SparqlParser.parse("SELECT ?o WHERE { ?s ?p ?o }").plan(), scope, QueryLimits.DEFAULT)) {
            while (s.hasNext()) {
                seen.add(((Term.Literal) s.next().get("o")).lexical());
            }
        }
        assertEquals(Set.of(rules1.graphIri), seen);
    }

    @Test
    void aScopeReadsOneShelf() {
        GraphScope.Rule.Subtrees s = scope(List.of(BANK), List.of(), members(policy2));
        assertEquals(s, s.narrowShelf(members(policy2)), "the same Shelf again changes nothing");
        assertThrows(IllegalArgumentException.class, () -> s.narrowShelf(new GraphScope.Rule.Shelf(UUID.randomUUID(), 1, "SELECT NULL::uuid AS card_id")));
        assertThrows(GraphException.class, () -> new GraphScope.Rule.Shelf(null, 1, null));
        assertEquals("urn:focus:" + SHELF, members().iri().value());
    }
}
