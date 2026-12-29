// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.kit.KitStore;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphScope;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The PostgreSQL provider as the conformance kit's store: a fresh database, each kit graph a Domain KG's graph under {@code ou=Data,o=Bank}
 * ({@code g4} under {@code ou=Other,o=Bank}), read with the provider's own reader through a subtree scope of the whole Library.
 */
final class PgKitStores {

    private PgKitStores() {
    }

    /**
     * Gives each of the kit's Shelf graphs ({@code KitCases.SHELF_GRAPHS}) an Edition of its own, published, as a Domain KG slice of it would
     * have, and returns the membership SQL of a Shelf whose members are those Editions. The graphs stay where they are, so the scope of the
     * whole Library still reads them.
     */
    private static String shelfMembers(GraphTestDatabase db, Map<Term.Iri, List<Quad>> graphs) throws java.sql.SQLException {
        CatalogFixture fx = new CatalogFixture(db.ds);
        try (Connection c = db.ds.getConnection(); java.sql.Statement st = c.createStatement()) {
            // an Edition's chain is its Library's: the kit's graphs sit under ou=Data,o=Bank, whose Library the kit never made
            st.execute("INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES ('o=Bank', '"
                    + CallNumber.parse("o=Bank").ltree() + "'::ltree, ARRAY['o'], 'LIBRARY', 'Bank') ON CONFLICT DO NOTHING");
        }
        Instant t = Instant.parse("2026-01-01T00:00:00Z");
        List<String> cards = new java.util.ArrayList<>();
        for (Term.Iri g : graphs.keySet()) {
            if (!com.ash.suci.graph.kit.KitCases.SHELF_GRAPHS.contains(g.value())) {
                continue;
            }
            String slug = g.value().substring("urn:kg:".length());
            String volume;
            try (Connection c = db.ds.getConnection(); java.sql.PreparedStatement ps = c.prepareStatement("INSERT INTO library_nodes (call_number, ltree_path, "
                    + "rdn_types, node_type, display_name) VALUES (?, ?::ltree, ARRAY['o','ou','cn'], 'VOLUME', ?) RETURNING node_id::text")) {
                ps.setString(1, "cn=" + slug + ",ou=Data,o=Bank");
                ps.setString(2, CallNumber.parse("cn=" + slug + ",ou=Data,o=Bank").ltree());
                ps.setString(3, slug);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    volume = rs.getString(1);
                }
            }
            CatalogFixture.Card card = fx.card(volume, 1, t, null, null);
            fx.event(card, "PUBLISHED", t.plusSeconds(60));
            try (Connection c = db.ds.getConnection(); java.sql.PreparedStatement ps = c.prepareStatement("UPDATE rdf_graphs SET card_id = ?::uuid WHERE iri = ?")) {
                ps.setString(1, card.cardId);
                ps.setString(2, g.value());
                ps.executeUpdate();
            }
            cards.add("'" + card.cardId + "'::uuid");
        }
        return "SELECT cc.card_id, cc.volume_node_id FROM catalog_cards cc WHERE cc.card_id IN (" + String.join(", ", cards) + ")";
    }

    static KitStore open(Map<Term.Iri, List<Quad>> graphs) throws Exception {
        GraphTestDatabase db = GraphTestDatabase.create();
        try {
            PgTransactionalWriter w = new PgTransactionalWriter(db.ds);
            try (Connection c = db.ds.getConnection()) {
                c.setAutoCommit(false);
                for (Map.Entry<Term.Iri, List<Quad>> e : graphs.entrySet()) {
                    String node = e.getKey().value().endsWith("g4") ? "ou=Other,o=Bank" : "ou=Data,o=Bank";
                    GraphTestDatabase.domainKg(c, e.getKey().value().substring("urn:kg:".length()), CallNumber.parse(node));
                    PgTransactionalWriter.place(c, e.getKey(), GraphTier.DOMAIN, CallNumber.parse(node));
                    w.apply(c, List.of(new GraphChange.CreateGraph("load-" + e.getKey().value(), e.getKey(), GraphTier.DOMAIN, e.getValue())));
                }
                c.commit();
            }
            String members = shelfMembers(db, graphs);
            Instant later = Instant.now().plus(Duration.ofDays(1));
            GraphScope.Rule.Subtrees all = new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")), List.of(), later, later);
            GraphScope scope = new GraphScope(all, later, "tester", null);
            // the Shelf's membership is the catalogue's to work out (MembershipSql); the kit checks the provider's part: given the member cards,
            // it reads their graphs and nothing else
            GraphScope shelf = new GraphScope(all.narrowShelf(new GraphScope.Rule.Shelf(java.util.UUID.fromString("5e1f0000-0000-4000-8000-00000000c1c1"), 1,
                    members)), later, "tester", null);
            return new KitStore(new PgGraphReader(db.ds), scope, db, shelf);
        } catch (Exception | Error e) {
            db.close();
            throw e;
        }
    }
}
