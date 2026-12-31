// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.core.keys.LocalMasterKey;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A shred during a bulk load (S9 gate 9, Sprint 10). The bulk loader holds the term dictionary's lock shared for the whole load; dropping a
 * graph needs it exclusively. A shred now waits for it only a bounded time, gives everything back (its key row, its place in the lock's
 * queue) and tries again, so Dock graph writes queued behind it wait at most that time; it fails in one sentence if the load outlasts its
 * attempts, and the key is then untouched. The graph store's writer is stood in for by a shredder that takes the same lock.
 */
class ShredDuringBulkLoadTest {

    /** TermCollector.LOCK in suci-graph-pg ("SuciTerf"). */
    static final long TERM_LOCK = 0x5375636954657266L;
    static final CallNumber POLICY = CallNumber.parse("cn=Loaded,ou=Credit,ou=Risk,o=Bank");
    static final byte[] MASTER = Envelope.newKey();
    static TestDatabase db;
    static PgEditionKeys keys;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        dir.add(CallNumber.parse("ou=Risk,o=Bank"), NodeType.WING, "Risk");
        dir.add(POLICY.parent(), NodeType.STACK, "Credit");
        dir.add(POLICY, NodeType.VOLUME, "Loaded");
        keys = new PgEditionKeys(db.ds, (provider, ref) -> new LocalMasterKey(ref, MASTER)).shredRetry(Duration.ofMillis(400), 2);
        keys.addRing("bank-2026", "LOCAL", "bank-2026.key", CallNumber.parse("o=Bank"), "setup");
        keys.onShred((c, iris) -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
                ps.setLong(1, TERM_LOCK);
                ps.execute();
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE rdf_graphs SET dropped_at = now() WHERE iri = ANY(?)")) {
                ps.setArray(1, c.createArrayOf("text", iris.toArray()));
                ps.executeUpdate();
            }
        });
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void aShredWaitsABoundedTimeLetsDockWritesThroughAndSucceedsOnceTheLoadEnds() throws Exception {
        EditionKey key = keys.newEditionKey(POLICY);
        UUID card = card(key.keyId());
        UUID approval = ShredApproval.of(db.ds, key.keyId());       // S17 review L13: three people, the custodian the third
        try (Connection load = db.ds.getConnection()) {
            lock(load, "pg_advisory_lock_shared");                   // the bulk load, for its whole run
            CompletableFuture<Void> shred = CompletableFuture.runAsync(() -> keys.destroy(key.keyId(), "custodian", approval));
            Thread.sleep(150);                                       // the shred is waiting for the lock
            long t0 = System.nanoTime();
            try (Connection dock = db.ds.getConnection()) {
                dock.setAutoCommit(false);
                lock(dock, "pg_advisory_xact_lock_shared");          // a Dock graph write, queued behind the shred's request
                dock.commit();
            }
            long waited = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(waited < 2_000, "a Dock write waits at most about one bounded wait, not the whole load: " + waited + " ms");
            var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> shred.get(30, TimeUnit.SECONDS));
            assertTrue(e.getCause() instanceof KeyException, e.toString());
            assertTrue(e.getCause().getMessage().contains("bulk load"), e.getCause().getMessage());
            assertEquals("ACTIVE", keys.state(key.keyId()).orElseThrow(), "a shred that gave up changed nothing");
            unlock(load);
        }
        keys.destroy(key.keyId(), "custodian", approval);
        assertEquals("DESTROYED", keys.state(key.keyId()).orElseThrow());
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT dropped_at IS NOT NULL, current_setting('lock_timeout') FROM rdf_graphs WHERE card_id = '" + card + "'")) {
            rs.next();
            assertTrue(rs.getBoolean(1), "the graph went with the key");
            assertEquals("0", rs.getString(2), "the bounded wait was the shred's own, never a session's");
        }
    }

    private static void lock(Connection c, String fn) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + fn + "(?)")) {
            ps.setLong(1, TERM_LOCK);
            ps.execute();
        }
    }

    private static void unlock(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_unlock_shared(?)")) {
            ps.setLong(1, TERM_LOCK);
            ps.execute();
        }
    }

    private static UUID card(String keyId) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL') "
                    + "ON CONFLICT DO NOTHING");
            UUID card;
            try (ResultSet rs = st.executeQuery("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                    + "signed_manifest, protection, key_id, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, 1, 'v=1,cn=Loaded', repeat('a', 64), "
                    + "'\\x00', 'sk-test', '{}', 'ENVELOPE', '" + keyId + "', 'delta', 's1', 'urn:dn:loaded' FROM library_nodes WHERE call_number = '" + POLICY
                    + "' RETURNING card_id")) {
                rs.next();
                card = rs.getObject(1, UUID.class);
            }
            st.execute("INSERT INTO rdf_graphs (iri, tier, card_id, ltree_path) SELECT 'urn:dn:loaded', 'EDITION', '" + card + "', ltree_path FROM library_nodes "
                    + "WHERE call_number = '" + POLICY + "'");
            return card;
        }
    }
}
