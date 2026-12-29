// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Schema 0.25.0 (Sprint 13 foundation): the Shelves tables and what they refuse (a Study Table that is not static or does not expire within 90
 * days, two ACTIVE versions, a rewritten version, a pin to another Volume's Edition, a home that is not a Library or a Wing, a changed Shelf);
 * SHELF graphs that are only ever one member Edition's, placed at its Volume by the database whatever the writer says; the permissions
 * shelf.create and shelf.share; model cards' languages; a move that takes a Shelf's routing roots and Volume index with it.
 */
class ShelvesSchemaTest {

    static TestDatabase db;
    static final String SHELF = "5e1f0000-0000-4000-8000-000000000001", TABLE = "5e1f0000-0000-4000-8000-000000000002";
    static final String CARD = "ca4d0000-0000-4000-8000-000000000001", OTHER_CARD = "ca4d0000-0000-4000-8000-000000000002";

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        dir.add(CallNumber.parse("ou=Risk,o=Bank"), NodeType.WING, "Risk");
        dir.add(CallNumber.parse("ou=Ops,o=Bank"), NodeType.WING, "Ops");
        dir.add(CallNumber.parse("ou=S,ou=Risk,o=Bank"), NodeType.STACK, "S");
        dir.add(CallNumber.parse("cn=V,ou=S,ou=Risk,o=Bank"), NodeType.VOLUME, "V");
        dir.add(CallNumber.parse("cn=W,ou=S,ou=Risk,o=Bank"), NodeType.VOLUME, "W");
        exec("INSERT INTO principals (principal_id, kind, display_name) VALUES ('u1', 'USER', 'U1'), ('u2', 'USER', 'U2')");
        exec("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        card(CARD, "cn=V,ou=S,ou=Risk,o=Bank");
        card(OTHER_CARD, "cn=W,ou=S,ou=Risk,o=Bank");
        exec("INSERT INTO shelves (shelf_id, kind, home_node_id, owner, created_by) SELECT '" + SHELF + "', 'SHELF', node_id, 'u1', 'u1' FROM library_nodes "
                + "WHERE call_number = 'ou=Risk,o=Bank'");
        exec("INSERT INTO shelves (shelf_id, kind, owner, created_by) VALUES ('" + TABLE + "', 'STUDY_TABLE', 'u1', 'u1')");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void theVersionIsTheBuildsOwn() throws SQLException {
        assertEquals(List.of(SchemaFile.VERSION), strings("SELECT version FROM schema_info"));
        assertEquals("0.25.0", SchemaFile.VERSION);
    }

    @Test
    void readersWritersCuratorsAndAgentsMakeShelvesAndCuratorsShareThem() throws SQLException {
        assertEquals(List.of("agent", "curator", "reader", "system-admin", "writer"),
                strings("SELECT role_id FROM role_permissions WHERE permission = 'shelf.create' ORDER BY 1"));
        assertEquals(List.of("curator", "system-admin"), strings("SELECT role_id FROM role_permissions WHERE permission = 'shelf.share' ORDER BY 1"));
    }

    @Test
    void aShelfIsHomedAtALibraryOrAWingAndNeverChanged() throws SQLException {
        assertEquals("23514", state("INSERT INTO shelves (kind, owner, created_by) VALUES ('SHELF', 'u1', 'u1')"), "a homed Shelf needs its home");
        assertEquals("23514", state("INSERT INTO shelves (kind, home_node_id, owner, created_by) SELECT 'SHELF', node_id, 'u1', 'u1' FROM library_nodes "
                + "WHERE call_number = 'cn=V,ou=S,ou=Risk,o=Bank'"), "a Volume is no home");
        assertTrue(message("UPDATE shelves SET owner = 'u2' WHERE shelf_id = '" + SHELF + "'").contains("append-only"));
        assertTrue(message("DELETE FROM shelves WHERE shelf_id = '" + SHELF + "'").contains("append-only"));
    }

    @Test
    void aStudyTableIsStaticAndExpiresWithinNinetyDays() throws SQLException {
        String insert = "INSERT INTO shelf_versions (shelf_id, version, name, mode, rule, rule_sha256, state, active_from, created_by, expires_at) VALUES ('"
                + TABLE + "', 9, 'T', ";
        assertTrue(message(insert + "'DYNAMIC', '{\"under\":[]}', repeat('a', 64), 'ACTIVE', now(), 'u1', now() + interval '1 day')").contains("static"));
        assertTrue(message(insert + "'STATIC', NULL, NULL, 'ACTIVE', now(), 'u1', NULL)").contains("expiry"));
        assertTrue(message(insert + "'STATIC', NULL, NULL, 'ACTIVE', now(), 'u1', now() + interval '91 days')").contains("90 days"));
        inRollback(insert + "'STATIC', NULL, NULL, 'ACTIVE', now(), 'u1', now() + interval '30 days')");
    }

    @Test
    void aShelfHasOneActiveAndOnePendingVersionAndVersionsAreOnlyClosed() throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            String v = "INSERT INTO shelf_versions (shelf_id, version, name, mode, rule, rule_sha256, state, active_from, created_by) VALUES ('" + SHELF + "', ";
            st.execute(v + "1, 'S', 'STATIC', NULL, NULL, 'ACTIVE', now(), 'u1')");
            st.execute(v + "2, 'S', 'DYNAMIC', '{\"under\":[\"ou=Risk,o=Bank\"]}', repeat('b', 64), 'PENDING', NULL, 'u1')");
            assertEquals("23505", state(c, v + "3, 'S', 'STATIC', NULL, NULL, 'ACTIVE', now(), 'u1')"), "one ACTIVE version");
            assertEquals("23505", state(c, v + "3, 'S', 'HYBRID', '{}', repeat('c', 64), 'PENDING', NULL, 'u1')"), "one PENDING version");
            assertEquals("23514", state(c, v + "3, 'S', 'DYNAMIC', NULL, NULL, 'ABANDONED', NULL, 'u1')"), "a dynamic version has its rule");
            assertEquals("23514", state(c, v + "3, 'S', 'STATIC', '{}', repeat('d', 64), 'ABANDONED', NULL, 'u1')"), "a static version has none");
            assertEquals("42501", state(c, "UPDATE shelf_versions SET state = 'SUPERSEDED' WHERE shelf_id = '" + SHELF + "' AND version = 1"));
            // the switch: the old row closed, the new one a new row, in one transaction
            // (clock_timestamp: here the PENDING row was written in the same transaction, which a real switch never is)
            st.execute("UPDATE shelf_versions SET tx_to = clock_timestamp() WHERE shelf_id = '" + SHELF + "' AND tx_to IS NULL");
            st.execute("INSERT INTO shelf_versions (shelf_id, version, name, mode, rule, rule_sha256, state, active_from, created_by, tx_from) VALUES ('" + SHELF
                    + "', 2, 'S', 'DYNAMIC', '{\"under\":[\"ou=Risk,o=Bank\"]}', repeat('b', 64), 'ACTIVE', now(), 'u1', clock_timestamp())");
            assertEquals("42501", state(c, "UPDATE shelf_versions SET tx_to = now() + interval '1 day' WHERE tx_to IS NOT NULL"), "closed once");
            c.rollback();
        }
    }

    @Test
    void aPinNamesAnEditionOfTheVolumeItselfAndOnlyIncludes() throws SQLException {
        String member = "INSERT INTO shelf_members (shelf_id, node_id, effect, pinned_card, added_by) SELECT '" + SHELF + "', node_id, ";
        String at = " FROM library_nodes WHERE call_number = 'cn=V,ou=S,ou=Risk,o=Bank'";
        inRollback(member + "'INCLUDE', '" + CARD + "', 'u1'" + at);
        assertTrue(message(member + "'INCLUDE', '" + OTHER_CARD + "', 'u1'" + at).contains("Volume itself"));
        assertEquals("23514", state(member + "'EXCLUDE', '" + CARD + "', 'u1'" + at));
        inRollback(member + "'EXCLUDE', NULL, 'u1' FROM library_nodes WHERE call_number = 'ou=S,ou=Risk,o=Bank'");
    }

    @Test
    void aShelfGraphIsOneMemberEditionsAndTheDatabasePlacesIt() throws SQLException {
        String iri = "urn:focus:" + SHELF + "/" + CARD;
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            // a writer that names another place, a card or a KG is overruled: the place is the Edition's Volume
            st.execute("INSERT INTO rdf_graphs (iri, tier, ltree_path, card_id) VALUES ('" + iri + "', 'SHELF', 'o_Bank.ou_Ops', '" + OTHER_CARD + "')");
            assertEquals(List.of(CARD + " " + CallNumber.parse("cn=V,ou=S,ou=Risk,o=Bank").ltree()),
                    strings(c, "SELECT card_id || ' ' || ltree_path::text FROM rdf_graphs WHERE iri = '" + iri + "'"));
            st.execute("UPDATE rdf_graphs SET ltree_path = 'o_Bank.ou_Ops' WHERE iri = '" + iri + "'");
            assertEquals(List.of(CallNumber.parse("cn=V,ou=S,ou=Risk,o=Bank").ltree()), strings(c, "SELECT ltree_path::text FROM rdf_graphs WHERE iri = '" + iri + "'"),
                    "an update cannot move it either");
            c.rollback();
        }
        assertTrue(message("INSERT INTO rdf_graphs (iri, tier, ltree_path) VALUES ('urn:focus:anything', 'SHELF', 'o_Bank')").contains("urn:focus:<shelf id>/<card id>"));
        assertTrue(message("INSERT INTO rdf_graphs (iri, tier) VALUES ('urn:focus:" + TABLE.replace('2', '9') + "/" + CARD + "', 'SHELF')").contains("no shelf"));
        assertTrue(message("INSERT INTO rdf_graphs (iri, tier) VALUES ('urn:focus:" + SHELF + "/" + CARD.replace('1', '7') + "', 'SHELF')").contains("no Edition"));
        assertEquals(List.of(), strings("SELECT iri FROM rdf_graphs WHERE tier = 'SHELF'"), "no SHELF graph is left");
    }

    @Test
    void anLlmCardListsItsLanguagesAndAnotherKindMayNot() throws SQLException {
        String card = "INSERT INTO model_cards (model, version, kind, lock_entry, lock_entry_sha256, intended_use, out_of_scope_use, limits, training_data, "
                + "risk_tier, owner, monitoring, human_oversight, card, card_sha256, created_by, languages) VALUES ('m', 1, ";
        String tail = ", '{}', repeat('a', 64), 'i', 'o', 'l', 't', 'LOW', 'u1', 'm', 'h', '{}', repeat('b', 64), 'u1', ";
        assertEquals("23514", state(card + "'LLM'" + tail + "NULL)"), "an LLM card is limited to its exam's languages");
        for (String bad : List.of("ARRAY['EN']", "ARRAY['eng']", "ARRAY['en', NULL]", "ARRAY[]::text[]")) {
            assertEquals("23514", state(card + "'LLM'" + tail + bad + ")"), bad);
        }
        inRollback(card + "'LLM'" + tail + "ARRAY['en', 'fr'])");
        inRollback(card + "'EMBED'" + tail + "NULL)");
    }

    @Test
    void aMoveTakesAShelfsRoutingRootsAndVolumeIndexWithIt() throws SQLException {
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(CallNumber.parse("ou=M,ou=Risk,o=Bank"), NodeType.STACK, "M");
        dir.add(CallNumber.parse("cn=X,ou=M,ou=Risk,o=Bank"), NodeType.VOLUME, "X");
        exec("INSERT INTO shelf_rule_roots (shelf_id, version, root_node_id, root_path) SELECT '" + SHELF + "', 1, node_id, ltree_path FROM library_nodes "
                + "WHERE call_number IN ('ou=M,ou=Risk,o=Bank', 'ou=Risk,o=Bank')");
        exec("INSERT INTO shelf_volume_index (shelf_id, version, path_ord, volume_node_id) SELECT '" + SHELF + "', 1, ltree_path, node_id FROM library_nodes "
                + "WHERE call_number = 'cn=X,ou=M,ou=Risk,o=Bank'");
        new PgStacks(db.ds).move(CallNumber.parse("ou=M,ou=Risk,o=Bank"), CallNumber.parse("ou=M,ou=Ops,o=Bank"), "u1");
        assertEquals(java.util.Set.of(CallNumber.parse("ou=Risk,o=Bank").ltree(), CallNumber.parse("ou=M,ou=Ops,o=Bank").ltree()),
                java.util.Set.copyOf(strings("SELECT root_path::text FROM shelf_rule_roots")), "the moved root follows; the Wing it left stays");
        assertEquals(List.of(CallNumber.parse("cn=X,ou=M,ou=Ops,o=Bank").ltree()), strings("SELECT path_ord::text FROM shelf_volume_index"));
        exec("DELETE FROM shelf_rule_roots");
        exec("DELETE FROM shelf_volume_index");
    }

    // ------------------------------------------------------------------------------------------------------------------------- helpers

    private static void card(String id, String volume) throws SQLException {
        exec("INSERT INTO catalog_cards (card_id, volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, protection, "
                + "lake_format, lake_snapshot_ref, edition_graph_uri) SELECT '" + id + "', node_id, 1, 'v=1," + volume + "', repeat('a', 64), '\\x00', 'sk-test', "
                + "'{}', 'NONE', 'delta', 's', 'urn:dn:" + id + "' FROM library_nodes WHERE call_number = '" + volume + "'");
    }

    /** Runs {@code sql} in a transaction that is rolled back: it must succeed. */
    private static void inRollback(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute(sql);
            c.rollback();
        }
    }

    private static String state(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                return state(c, sql);
            } finally {
                c.rollback();
            }
        }
    }

    /** The SQLSTATE {@code sql} fails with, inside the caller's transaction (kept usable by a savepoint). */
    private static String state(Connection c, String sql) throws SQLException {
        java.sql.Savepoint sp = c.setSavepoint();
        try (Statement st = c.createStatement()) {
            SQLException e = assertThrows(SQLException.class, () -> st.execute(sql), sql);
            return e.getSQLState();
        } finally {
            c.rollback(sp);
        }
    }

    private static String message(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            try {
                return assertThrows(SQLException.class, () -> st.execute(sql), sql).getMessage();
            } finally {
                c.rollback();
            }
        }
    }

    private static void exec(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static List<String> strings(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            return strings(c, sql);
        }
    }

    private static List<String> strings(Connection c, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }
}
