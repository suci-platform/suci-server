// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.ScopeSql;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphScope;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The tier and Domain KG selectors of a subtree scope (Sprint 9, §2): they only ever narrow. A Volume holds a published Edition with its
 * graph, its slices of two KGs and its mention slice, an unpublished Edition with a slice, reference data of one KG and a Shelf graph.
 */
class ScopeSelectorsTest {

    static final Instant LATER = Instant.parse("2100-01-01T00:00:00Z");
    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), OPS = CallNumber.parse("ou=Ops,o=Bank");
    static final Term.Iri ALPHA = new Term.Iri("urn:kg:alpha"), BETA = new Term.Iri("urn:kg:beta");
    static GraphTestDatabase db;
    static String edition, hiddenEdition, alphaSlice, betaSlice, mentions, hiddenSlice, hiddenMentions, SHELF;
    static final String ALPHA_REF = "urn:kg:alpha/reference", SHELF_ID = "5e1f0000-0000-4000-8000-0000000000aa";

    @BeforeAll
    static void build() throws SQLException {
        db = GraphTestDatabase.create(3);
        CatalogFixture fx = new CatalogFixture(db.ds);
        fx.node(BANK, NodeType.LIBRARY);
        fx.node(RISK, NodeType.WING);
        fx.node(OPS, NodeType.WING);
        fx.node(RISK.child("ou", "Policies"), NodeType.STACK);
        String volume = fx.node(RISK.child("ou", "Policies").child("cn", "Policy"), NodeType.VOLUME);
        Instant t = Instant.parse("2026-01-01T00:00:00Z");
        CatalogFixture.Card shown = fx.card(volume, 1, t, null, null);
        fx.event(shown, "PUBLISHED", t.plusSeconds(60));
        CatalogFixture.Card notYet = fx.card(volume, 2, t.plusSeconds(3600), null, null);   // committed, never published
        edition = shown.graphIri;
        hiddenEdition = notYet.graphIri;
        alphaSlice = "urn:kg:alpha/" + shown.cardId;
        betaSlice = "urn:kg:beta/" + shown.cardId;
        mentions = "urn:kg:mentions/" + shown.cardId;
        hiddenSlice = "urn:kg:alpha/" + notYet.cardId;
        hiddenMentions = "urn:kg:mentions/" + notYet.cardId;
        SHELF = "urn:focus:" + SHELF_ID + "/" + shown.cardId;
        PgTransactionalWriter writer = new PgTransactionalWriter(db.ds);
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            GraphTestDatabase.domainKg(c, "alpha", RISK);
            GraphTestDatabase.domainKg(c, "beta", BANK);
            for (String g : List.of(edition, hiddenEdition)) {
                writer.apply(c, List.of(new GraphChange.CreateGraph("e-" + g, new Term.Iri(g), GraphTier.EDITION, List.of(stmt(g)))));
            }
            for (String g : List.of(alphaSlice, betaSlice, mentions, hiddenSlice, hiddenMentions, ALPHA_REF)) {
                writer.apply(c, List.of(new GraphChange.CreateGraph("d-" + g, new Term.Iri(g), GraphTier.DOMAIN, List.of(stmt(g)))));
            }
            // no writer makes a Shelf graph (Sprint 13); the database places one at its member Edition's Volume, whatever the row says
            try (Statement st = c.createStatement()) {
                st.execute("INSERT INTO principals (principal_id, kind, display_name) VALUES ('test', 'USER', 'Test')");
                st.execute("INSERT INTO shelves (shelf_id, kind, home_node_id, owner, created_by) SELECT '" + SHELF_ID + "', 'SHELF', node_id, 'test', 'test' "
                        + "FROM library_nodes WHERE call_number = '" + RISK + "'");
                st.execute("INSERT INTO rdf_graphs (iri, tier, ltree_path) VALUES ('" + SHELF + "', 'SHELF', '" + OPS.ltree() + "')");
            }
            c.commit();
        }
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

    static Set<String> admitted(GraphScope.Rule.Subtrees rule) throws SQLException {
        GraphScope scope = new GraphScope(rule, LATER, "selectors", null);
        Set<String> out = new TreeSet<>();
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT iri FROM rdf_graphs WHERE graph_id IN (" + ScopeSql.cte(scope, false) + ")")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    static GraphScope.Rule.Subtrees under(CallNumber at, Set<GraphTier> tiers, Set<Term.Iri> kgs) {
        return new GraphScope.Rule.Subtrees(List.of(at), List.of(), LATER, LATER, tiers, kgs);
    }

    @Test
    void byDefaultEditionGraphsAndDomainGraphsAreAdmittedAndShelfGraphsAndBuiltInSlicesAreNot() throws SQLException {
        assertEquals(Set.of(edition, alphaSlice, betaSlice, ALPHA_REF), admitted(under(BANK, null, null)), "mentions stay out of the default (Sprint 10)");
        assertEquals(Set.of(edition, alphaSlice, betaSlice, ALPHA_REF), admitted(new GraphScope.Rule.Subtrees(List.of(BANK), List.of(),
                LATER, LATER)), "the form before Sprint 9 is the same scope");
    }

    @Test
    void tiersNarrowToTheKindsNamed() throws SQLException {
        assertEquals(Set.of(edition), admitted(under(BANK, Set.of(GraphTier.EDITION), null)));
        assertEquals(Set.of(alphaSlice, betaSlice, ALPHA_REF), admitted(under(BANK, Set.of(GraphTier.DOMAIN), null)));
        assertEquals(Set.of(edition, SHELF), admitted(under(BANK, Set.of(GraphTier.EDITION, GraphTier.SHELF), null)), "Shelf graphs when asked for");
    }

    @Test
    void kgsNarrowDomainGraphsToTheKgsNamedAndLeaveOtherTiersAlone() throws SQLException {
        assertEquals(Set.of(edition, alphaSlice, ALPHA_REF), admitted(under(BANK, null, Set.of(ALPHA))), "no other KG's slices, no mention slices");
        assertEquals(Set.of(betaSlice), admitted(under(BANK, Set.of(GraphTier.DOMAIN), Set.of(BETA))));
        assertEquals(Set.of(edition), admitted(under(BANK, null, Set.of(new Term.Iri("urn:kg:nonexistent")))), "a KG that does not exist adds nothing");
    }

    @Test
    void theMentionsSelectorAdmitsMentionSlicesOnlyAndOnlyWhenNamed() throws SQLException {
        Term.Iri m = new Term.Iri("urn:kg:mentions");
        assertEquals(Set.of(mentions), admitted(under(BANK, Set.of(GraphTier.DOMAIN), Set.of(m))), "not the unpublished Edition's mentions");
        assertEquals(Set.of(edition, mentions), admitted(under(BANK, null, Set.of(m))), "Edition graphs are another tier");
        assertEquals(Set.of(alphaSlice, ALPHA_REF, mentions), admitted(under(BANK, Set.of(GraphTier.DOMAIN), Set.of(m, ALPHA))), "with a KG beside it");
        assertEquals(Set.of(), admitted(under(BANK, Set.of(GraphTier.DOMAIN), Set.of(new Term.Iri("urn:kg:facts")))), "no facts slices in this world");
        assertEquals(Set.of(), admitted(under(OPS, Set.of(GraphTier.DOMAIN), Set.of(m))), "naming mentions never reaches outside the subtrees");
    }

    @Test
    void selectorsNeverWidenTheSubtreesOrThePublicationRule() throws SQLException {
        assertEquals(Set.of(), admitted(under(OPS, Set.of(GraphTier.EDITION, GraphTier.DOMAIN, GraphTier.SHELF), Set.of(ALPHA, BETA))),
                "naming a KG does not reach its slices outside the subtrees");
        assertEquals(Set.of(), admitted(under(OPS, null, Set.of(BETA))), "nor the KG defined above: a slice lives at its Edition's Volume");
        assertEquals(Set.of(alphaSlice, ALPHA_REF), admitted(under(BANK, Set.of(GraphTier.DOMAIN), Set.of(ALPHA))),
                "the unpublished Edition's slice stays out, KG named or not");
        GraphScope.Rule.Subtrees denied = new GraphScope.Rule.Subtrees(List.of(BANK), List.of(RISK), LATER, LATER, null, Set.of(ALPHA));
        assertEquals(Set.of(), admitted(denied), "a denied subtree stays denied");
    }
}
