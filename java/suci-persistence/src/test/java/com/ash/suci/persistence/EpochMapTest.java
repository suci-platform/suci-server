// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The epoch map and the proof (Sprint 10, §0): {@link Epochs} lists every epoch and the tables it depends on. Against a database built from
 * the schema file, this proves that:
 * <ul>
 * <li>the epochs in the database are exactly the map's;</li>
 * <li>every listed table has one enabled statement trigger that bumps exactly the epochs the map gives it, for every statement the map says
 * counts (TRUNCATE included), and no trigger bumps an epoch for a table the map does not list: so no statement can change a listed table
 * without its epochs moving in the same transaction;</li>
 * <li>a real change to each table moves its epochs, and only those, inside the changing transaction; a new Wing, a display name
 * and a key's last use move nothing; a new Library moves acl and library-card-scope (a conditional row trigger); a SCIM-sized burst
 * of statements moves each epoch once;</li>
 * <li>no Java source bumps an epoch itself except the bulk loader (whose change is not a table the map can list).</li>
 * </ul>
 */
class EpochMapTest {

    static TestDatabase db;
    static final String SHELF = "5e1f0000-0000-4000-8000-000000000001";
    static final String WALL = "3a110000-0000-4000-8000-000000000001", CROSS = "3a110000-0000-4000-8000-000000000002",
            GLASS = "3a110000-0000-4000-8000-000000000003", CROSSING = "3a110000-0000-4000-8000-000000000004",
            GRANT = "3a110000-0000-4000-8000-000000000005", INSIDE = "3a110000-0000-4000-8000-000000000006";

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES ('o=Bank', 'o_Bank', ARRAY['o'], 'LIBRARY', 'Bank')");
            st.execute("INSERT INTO principals (principal_id, kind, display_name) VALUES ('u1', 'USER', 'U1'), ('u2', 'USER', 'U2'), ('g1', 'GROUP', 'G1'), "
                    + "('a1', 'AGENT', 'A1')");
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
            st.execute("INSERT INTO access_keys (key_id, principal_id, secret_sha256, label, created_by, expires_at) VALUES ('ak_0123456789abcdef', 'a1', "
                    + "repeat('a', 64), 'k', 'u1', now() + interval '1 day')");
            st.execute("INSERT INTO domain_kgs (slug, iri, display_name, node_id, created_by) SELECT 'risk', 'urn:kg:risk', 'Risk', node_id, 'u1' FROM library_nodes");
            st.execute("INSERT INTO shelves (shelf_id, kind, home_node_id, owner, created_by) SELECT '" + SHELF + "', 'SHELF', node_id, 'u1', 'u1' FROM library_nodes");
            // Sprint 17: a wall, an approved crossing and an approved break-glass, so a change to each barrier table has something to change
            st.execute("INSERT INTO walls (wall_id, code, created_by) VALUES ('" + WALL + "', 'W-1', 'u2')");
            st.execute("INSERT INTO admin_changes (change_id, kind, payload, proposed_by, reason, subject_principal, state, decided_by, decided_at) VALUES ('"
                    + CROSS + "', 'wall.cross', '{}', 'u1', 'r', 'u1', 'APPROVED', 'u2', now()), ('" + GLASS + "', 'breakglass.open', '{}', 'u1', 'r', 'u1', "
                    + "'APPROVED', 'u2', now()), ('" + INSIDE + "', 'wall.insider.add', '{}', 'u2', 'r', NULL, 'APPROVED', 'u1', now())");
            st.execute("INSERT INTO wall_crossings (crossing_id, wall_id, principal_id, reason_enc, key_enc, expires_at, change_id) VALUES ('" + CROSSING + "', '"
                    + WALL + "', 'u1', '\\x01', '\\x02', now() + interval '1 day', '" + CROSS + "')");
            st.execute("INSERT INTO break_glass_grants (grant_id, principal_id, node_id, reason_enc, key_enc, mode, expires_at, change_id) SELECT '" + GRANT
                    + "', 'u1', node_id, '\\x01', '\\x02', 'APPROVED', now() + interval '1 hour', '" + GLASS + "' FROM library_nodes");
        }
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void theDatabaseHasExactlyTheMapsEpochs() throws SQLException {
        assertEquals(Epochs.names(), new TreeSet<>(strings("SELECT cache_name FROM cache_epochs")));
    }

    @Test
    void everyListedTableHasOneStatementTriggerBumpingExactlyItsEpochsForEveryStatementThatCounts() throws SQLException {
        Map<String, Set<String>> found = new TreeMap<>();
        Set<String> rowFound = new TreeSet<>();
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT c.relname, t.tgname, t.tgtype, t.tgenabled, t.tgnargs, encode(t.tgargs, 'escape'), "
                        + "ARRAY(SELECT a.attname FROM unnest(t.tgattr::int2[]) k JOIN pg_attribute a ON a.attrelid = t.tgrelid AND a.attnum = k ORDER BY a.attname), "
                        + "pg_get_triggerdef(t.oid) "
                        + "FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid JOIN pg_proc p ON p.oid = t.tgfoid "
                        + "WHERE p.proname = 'epochs_bump' AND c.relnamespace = 'suci'::regnamespace ORDER BY 1")) {
            while (rs.next()) {
                String table = rs.getString(1);
                int type = rs.getInt(3);
                if ((type & 1) != 0) {
                    // a conditional row trigger: only the map's RowWatch may have one, with its event, condition and epochs
                    Epochs.RowWatch rw = Epochs.ROW_WATCH.get(table);
                    if (rw == null || rowFound.contains(table)) {
                        fail("the row trigger " + rs.getString(2) + " on " + table + " is not in the map, or is there twice");
                    }
                    assertEquals(4, type & (2 | 4 | 8 | 16 | 32 | 64), table + ": an AFTER INSERT row trigger");
                    assertEquals(Epochs.Event.INSERT, rw.event());
                    assertEquals("O", rs.getString(4), table + ": the row trigger is enabled");
                    assertTrue(rs.getString(8).contains("WHEN (" + rw.when() + ")"), table + ": the condition: " + rs.getString(8));
                    Set<String> rowEpochs = new TreeSet<>(Arrays.asList(rs.getString(6).split("\\\\000")));
                    rowEpochs.remove("");
                    assertEquals(rw.epochs(), rowEpochs, table + ": the epochs the row trigger bumps");
                    assertTrue(Epochs.bumpedBy(table).containsAll(rw.epochs()), table + ": its epochs depend on the table");
                    rowFound.add(table);
                    continue;
                }
                Epochs.Watch w = Epochs.WATCH.get(table);
                if (w == null) {
                    fail("the trigger " + rs.getString(2) + " bumps epochs for " + table + ", which the map does not list");
                }
                if (found.containsKey(table)) {
                    fail(table + " has two epoch triggers");
                }
                // tgtype bits: 1 ROW, 2 BEFORE, 4 INSERT, 8 DELETE, 16 UPDATE, 32 TRUNCATE, 64 INSTEAD
                assertEquals(0, type & (1 | 2 | 64), table + ": an AFTER ... FOR EACH STATEMENT trigger");
                assertEquals("O", rs.getString(4), table + ": the trigger is enabled");
                Set<Epochs.Event> events = EnumSet.noneOf(Epochs.Event.class);
                if ((type & 4) != 0) {
                    events.add(Epochs.Event.INSERT);
                }
                if ((type & 8) != 0) {
                    events.add(Epochs.Event.DELETE);
                }
                if ((type & 16) != 0) {
                    events.add(Epochs.Event.UPDATE);
                }
                if ((type & 32) != 0) {
                    events.add(Epochs.Event.TRUNCATE);
                }
                assertEquals(w.events(), events, table + ": the statements that bump");
                List<String> cols = new ArrayList<>(Arrays.asList((String[]) rs.getArray(7).getArray()));
                assertEquals(new TreeSet<>(w.columns()), new TreeSet<>(cols), table + ": the columns an UPDATE must set");
                String args = rs.getString(6);
                Set<String> epochs = new TreeSet<>(Arrays.asList(args.split("\\\\000")));
                epochs.remove("");
                assertEquals(Epochs.bumpedBy(table), epochs, table + ": the epochs bumped");
                found.put(table, epochs);
            }
        }
        assertEquals(Epochs.WATCH.keySet(), found.keySet(), "every table the map lists has its trigger");
        assertEquals(Epochs.ROW_WATCH.keySet(), rowFound, "every conditional row trigger the map lists is there");
        Epochs.DEPENDS_ON.forEach((epoch, tables) -> assertTrue(Epochs.WATCH.keySet().containsAll(tables), epoch + " depends on watched tables only"));
    }

    @Test
    void aChangeToEachTableMovesItsEpochsAndOnlyThoseInsideTheSameTransaction() throws SQLException {
        Map<String, String> change = new LinkedHashMap<>();
        change.put("library_acl_history", "INSERT INTO library_acl_history (node_id, principal_id, permission, effect, valid_from, granted_by) "
                + "SELECT node_id, 'u1', 'READ', 'ALLOW', now(), 'u2' FROM library_nodes WHERE call_number = 'o=Bank'");
        change.put("role_assignments", "INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) "
                + "VALUES ('u1', 'reader', 'o_Bank', now(), 'u2')");
        change.put("role_permissions", "INSERT INTO role_permissions VALUES ('reader', 'audit.read')");
        change.put("roles", "INSERT INTO roles (role_id, display_name, level) VALUES ('r-test', 'R', 'NODE')");
        change.put("group_members", "INSERT INTO group_members (group_id, member_id) VALUES ('g1', 'u1')");
        change.put("access_keys", "UPDATE access_keys SET revoked_at = now(), revoked_by = 'u1'");
        change.put("principals", "UPDATE principals SET active = FALSE WHERE principal_id = 'u2'");
        change.put("library_nodes", "UPDATE library_nodes SET ltree_path = 'o_Bank2' WHERE call_number = 'o=Bank'");
        change.put("domain_kgs", "UPDATE domain_kgs SET tx_to = now() + interval '1 second'");
        change.put("domain_routes", "INSERT INTO domain_routes (kg_id, ontology_iri) SELECT kg_id, 'http://ex.org/o' FROM domain_kgs");
        change.put("llm_policies", "INSERT INTO llm_policies (scope_path, set_by) VALUES ('o_Bank', 'u1')");
        change.put("ontology_editions", "INSERT INTO ontology_editions (version_iri, ontology_iri, version, title, linkml, owl, shacl, linkml_sha256, "
                + "owl_sha256, shacl_sha256, bundle_sha256, signature, signing_key_id, signed_manifest, published_by) VALUES ('http://ex.org/o/1', "
                + "'http://ex.org/o', '1', 'O', '', '', '', repeat('a', 64), repeat('a', 64), repeat('a', 64), repeat('a', 64), '\\x00', 'sk-test', '{}', 'u1')");
        change.put("ontology_bindings", "INSERT INTO ontology_editions (version_iri, ontology_iri, version, title, linkml, owl, shacl, linkml_sha256, "
                + "owl_sha256, shacl_sha256, bundle_sha256, signature, signing_key_id, signed_manifest, published_by) VALUES ('http://ex.org/b/1', "
                + "'http://ex.org/b', '1', 'B', '', '', '', repeat('a', 64), repeat('a', 64), repeat('a', 64), repeat('a', 64), '\\x00', 'sk-test', '{}', 'u1'); "
                + "INSERT INTO ontology_bindings (node_id, ontology_iri, version_iri, bound_by) SELECT node_id, 'http://ex.org/b', 'http://ex.org/b/1', 'u1' "
                + "FROM library_nodes");
        change.put("model_cards", "INSERT INTO model_cards (model, version, kind, lock_entry, lock_entry_sha256, intended_use, out_of_scope_use, "
                + "limits, training_data, risk_tier, owner, monitoring, human_oversight, card, card_sha256, created_by) VALUES ('m', 1, 'EMBED', '{}', "
                + "repeat('a', 64), 'i', 'o', 'l', 't', 'LOW', 'u1', 'm', 'h', '{}', repeat('b', 64), 'u1')");
        change.put("shelves", "INSERT INTO shelves (kind, owner, created_by) VALUES ('STUDY_TABLE', 'u1', 'u1')");
        change.put("shelf_versions", "INSERT INTO shelf_versions (shelf_id, version, name, mode, state, active_from, created_by) "
                + "SELECT shelf_id, 1, 'S', 'STATIC', 'ACTIVE', now(), 'u1' FROM shelves WHERE shelf_id = '" + SHELF + "'");
        change.put("shelf_members", "INSERT INTO shelf_members (shelf_id, node_id, effect, added_by) SELECT '" + SHELF + "', node_id, 'INCLUDE', 'u1' "
                + "FROM library_nodes WHERE call_number = 'o=Bank'");
        change.put("shelf_shares", "INSERT INTO shelf_shares (shelf_id, principal_id, role, shared_by) VALUES ('" + SHELF + "', 'u2', 'VIEW', 'u1')");
        change.put("embed_models", "INSERT INTO embed_models (model_id, sha256, dimensions, licence, added_by) VALUES ('m-test', repeat('c', 64), 128, "
                + "'MIT', 'u1')");
        change.put("embed_model_in_use", "UPDATE embed_model_in_use SET since = now()");
        change.put("embed_policies", "INSERT INTO embed_policies (scope_path, set_by) VALUES ('o_Bank', 'u1')");
        change.put("wall_states", "INSERT INTO wall_states (wall_id, state, set_by) VALUES ('" + WALL + "', 'OPEN', 'u2')");
        change.put("wall_nodes", "INSERT INTO wall_nodes (wall_id, node_id, set_by) SELECT '" + WALL + "', node_id, 'u2' FROM library_nodes");
        change.put("wall_insiders", "INSERT INTO wall_insiders (wall_id, principal_id, set_by, change_id) VALUES ('" + WALL + "', 'u1', 'u2', '" + INSIDE + "')");
        change.put("wall_crossings", "UPDATE wall_crossings SET ended_at = now(), ended_by = 'u2' WHERE crossing_id = '" + CROSSING + "'");
        change.put("break_glass_grants", "UPDATE break_glass_grants SET closed_at = now(), closed_by = 'u2' WHERE grant_id = '" + GRANT + "'");
        assertEquals(Epochs.WATCH.keySet(), change.keySet(), "a change for every watched table");
        for (Map.Entry<String, String> e : change.entrySet()) {
            try (Connection c = db.ds.getConnection()) {
                Map<String, Long> before = epochs(c);
                c.setAutoCommit(false);
                try (Statement st = c.createStatement()) {
                    st.execute(e.getValue());
                }
                Map<String, Long> inside = epochs(c);
                Set<String> moved = moved(before, inside);
                Set<String> expected = new TreeSet<>(Epochs.bumpedBy(e.getKey()));
                if (e.getKey().equals("ontology_bindings")) {
                    expected.addAll(Epochs.bumpedBy("ontology_editions"));       // its fixture publishes an ontology first
                }
                assertEquals(expected, moved, e.getKey() + ": the epochs moved inside the transaction");
                c.rollback();
            }
        }
    }

    @Test
    void aNewLibraryMovesTheAccessEpochsAndANewWingDoesNot() throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            Map<String, Long> before = epochs(c);
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES ('o=Vault', 'o_Vault', "
                        + "ARRAY['o'], 'LIBRARY', 'Vault'), ('o=Annex', 'o_Annex', ARRAY['o'], 'LIBRARY', 'Annex')");
            }
            assertEquals(Epochs.ROW_WATCH.get("library_nodes").epochs(), moved(before, epochs(c)), "a role over the installation reaches a new Library");
            Map<String, Long> inside = epochs(c);
            assertEquals(before.get(Epochs.ACL) + 1, inside.get(Epochs.ACL), "once per transaction, however many Libraries");
            c.rollback();
        }
    }

    @Test
    void whatChangesNobodysScopeMovesNothing() throws SQLException {
        for (String sql : List.of(
                "INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES ('ou=New,o=Bank', 'o_Bank.ou_New', "
                        + "ARRAY['o','ou'], 'WING', 'New')",
                "UPDATE library_nodes SET display_name = 'Renamed'",
                "INSERT INTO principals (principal_id, kind, display_name) VALUES ('u9', 'USER', 'U9')",
                "UPDATE principals SET display_name = 'X', email = 'x@example.org' WHERE principal_id = 'u1'",
                "UPDATE access_keys SET last_used_at = now()",
                "INSERT INTO walls (code, created_by) VALUES ('W-2', 'u2')")) {
            try (Connection c = db.ds.getConnection()) {
                Map<String, Long> before = epochs(c);
                c.setAutoCommit(false);
                try (Statement st = c.createStatement()) {
                    st.execute(sql);
                }
                assertEquals(Set.of(), moved(before, epochs(c)), sql);
                c.rollback();
            }
        }
    }

    @Test
    void aBurstOfStatementsInOneTransactionMovesEachEpochOnceAndCommitsWithIt() throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            Map<String, Long> before = epochs(c);
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                for (int i = 0; i < 200; i++) {
                    st.execute("INSERT INTO group_members (group_id, member_id, tx_from) VALUES ('g1', 'u2', now() + make_interval(secs => " + i + "))");
                }
            }
            c.commit();
            Map<String, Long> after = epochs(c);
            assertEquals(before.get(Epochs.ACL) + 1, after.get(Epochs.ACL));
            assertEquals(before.get(Epochs.LIBRARY_CARD_SCOPE) + 1, after.get(Epochs.LIBRARY_CARD_SCOPE));
            assertEquals(before.get(Epochs.KG_ROUTES), after.get(Epochs.KG_ROUTES));
        }
    }

    @Test
    void noJavaSourceBumpsAnEpochItselfExceptTheBulkLoader() throws IOException {
        Path root = Path.of("").toAbsolutePath().getParent();
        List<String> found = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java") && p.toString().contains("/src/main/")).toList()) {
                if (Files.readString(f).contains("bump_epoch(")) {
                    found.add(root.relativize(f).toString());
                }
            }
        }
        assertEquals(List.of("suci-graph-pg/src/main/java/com/ash/suci/graph/pg/bulk/BulkLoader.java"), found);
    }

    private static Map<String, Long> epochs(Connection c) throws SQLException {
        Map<String, Long> out = new TreeMap<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT cache_name, epoch FROM cache_epochs")) {
            while (rs.next()) {
                out.put(rs.getString(1), rs.getLong(2));
            }
        }
        return out;
    }

    private static Set<String> moved(Map<String, Long> before, Map<String, Long> after) {
        Set<String> out = new TreeSet<>();
        after.forEach((k, v) -> {
            if (!v.equals(before.get(k))) {
                out.add(k);
            }
        });
        return out;
    }

    private static List<String> strings(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }
}
