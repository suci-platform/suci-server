// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import static com.ash.suci.shelves.ShelfWorld.CREDIT;
import static com.ash.suci.shelves.ShelfWorld.PAY;
import static com.ash.suci.shelves.ShelfWorld.RISK;
import static com.ash.suci.shelves.ShelfWorld.cara;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgCluster;
import com.ash.suci.persistence.PgDirectory;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The matcher (S13 §2) on PostgreSQL: new Editions are matched against ACTIVE and PENDING versions whose roots cover them and no others; a
 * new Edition is hidden from a dynamic Shelf until matched (a lag, never a leak); a shred deletes the card's matches; one node holds the
 * lease and a stale token is refused; a new ontology Edition that changes a type atom's subclasses proposes a new PENDING version, and one
 * that changes nothing proposes none.
 */
class ShelfMatcherTest {

    static final String LOAN = "urn:x:Loan", MORTGAGE = "urn:x:Mortgage";
    /** The newest ontology Edition: v1 declares Loan; v2 adds Mortgage under it. */
    static volatile boolean v2;
    /** The newest Editions cannot be read (a recompile then fails). */
    static volatile boolean broken;
    static final TypeExpander TYPES = (cls, pinned) -> {
        if (broken && pinned.isEmpty()) {
            throw new IllegalStateException("the ontology store is not answering");
        }
        return (pinned.isEmpty() ? v2 : pinned.contains("urn:o:v2"))
                ? new TypeExpander.Expansion(Set.of(LOAN, MORTGAGE), Set.of("urn:o:v2"))
                : new TypeExpander.Expansion(Set.of(LOAN), Set.of("urn:o:v1"));
    };
    static final String POLICY = "{\"and\":[{\"under\":[\"ou=Risk,o=Bank\"]},{\"meta\":{\"source\":\"collected\",\"key\":\"t\",\"op\":\"eq\",\"value\":\"policy\"}}]}";
    static final Duration TTL = Duration.ofSeconds(30);

    static ShelfTestDatabase db;
    static ShelfWorld w;
    static PgShelves shelves;
    static PgCluster cluster;
    static ShelfMatcher matcher;

    @BeforeAll
    static void build() throws SQLException {
        db = ShelfTestDatabase.create();
        w = new ShelfWorld(db.ds);
        shelves = new PgShelves(db.ds, "test", TYPES);
        cluster = new PgCluster(db.ds);
        cluster.join("m1", "a1", "t");
        cluster.join("m2", "a2", "t");
        matcher = new ShelfMatcher(db.ds, cluster, TYPES, "m1", TTL);
        w.published(ShelfWorld.A, 1, "{\"t\":\"policy\"}");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static CallNumber volume(CallNumber stack) throws SQLException {
        CallNumber v = stack.child("cn", "V" + UUID.randomUUID().toString().substring(0, 8));
        new PgDirectory(db.ds).add(v, NodeType.VOLUME, "Doc");
        return v;
    }

    static UUID dynamic(String rule) {
        return dynamic(rule, RISK);
    }

    static UUID dynamic(String rule, CallNumber home) {
        return shelves.create(cara(), new PgShelves.Draft("SHELF", home, "S " + UUID.randomUUID(), null, "DYNAMIC", rule, null)).id();
    }

    static void backfill() {
        ShelfBackfill b = new ShelfBackfill(db.ds, TYPES, "m1");
        for (Optional<ShelfBackfill.Claim> k = b.claim(TTL); k.isPresent(); k = b.claim(TTL)) {
            RuleSql.Compiled rule = b.compile(k.get());
            while (b.batch(k.get(), rule, TTL) == ShelfBackfill.Outcome.MORE) {
                // to the end
            }
        }
    }

    static boolean matched(UUID shelf, UUID card) throws SQLException {
        return w.count("SELECT count(*) FROM shelf_matches WHERE shelf_id = '" + shelf + "' AND card_id = '" + card + "'") == 1;
    }

    static List<String> members(UUID id) {
        return shelves.members(cara(), id, null, null, null, 200).members().stream().map(m -> m.callNumber() + "@" + m.editionNo()).toList();
    }

    @Test
    void newEditionsAreMatchedAgainstActiveAndPendingVersionsTheirRootsCover() throws SQLException {
        UUID active = dynamic(POLICY);
        backfill();
        UUID pending = dynamic(POLICY);   // its backfill has not run
        assertTrue(matcher.runOnce().holder());
        CallNumber v = volume(CREDIT), ops = volume(PAY);
        UUID hit = w.published(v, 1, "{\"t\":\"policy\"}");
        UUID miss = w.published(volume(CREDIT), 1, "{\"t\":\"memo\"}");
        UUID outside = w.published(ops, 1, "{\"t\":\"policy\"}");
        // a lag, never a leak: readable, but not on the Shelf until matched
        assertFalse(members(active).contains(v + "@1"));
        matcher.runOnce();
        assertTrue(matched(active, hit));
        assertTrue(matched(pending, hit), "PENDING versions are matched too, so the switch loses nothing");
        assertFalse(matched(active, miss));
        assertEquals(0, w.count("SELECT count(*) FROM shelf_matches WHERE card_id = '" + outside + "'"), "outside every root: never evaluated");
        assertTrue(members(active).contains(v + "@1"));
        assertEquals(1, w.count("SELECT count(*) FROM shelf_volume_index WHERE shelf_id = '" + active + "' AND volume_node_id = '" + w.nodeId(v) + "'"));
    }

    @Test
    void aReleasedEditionIsMatchedAndItsHeldStateIsLeftToTheReader() throws SQLException {
        UUID id = dynamic(POLICY);
        backfill();
        matcher.runOnce();
        CallNumber v = volume(CREDIT);
        UUID held = w.card(v, 1, "{\"t\":\"policy\"}", null, false);
        w.event(held, "QUARANTINED");
        matcher.runOnce();
        assertFalse(matched(id, held), "never published: the matcher has nothing to do; a later backfill covers committed cards");
        w.event(held, "RELEASED");
        matcher.runOnce();
        assertTrue(matched(id, held));
        assertTrue(members(id).contains(v + "@1"));
    }

    @Test
    void aShredDeletesTheCardsMatches() throws SQLException {
        UUID id = dynamic(POLICY);
        backfill();
        CallNumber v = volume(CREDIT);
        UUID card = w.published(v, 1, "{\"t\":\"policy\"}");
        matcher.runOnce();
        assertTrue(matched(id, card));
        w.event(card, "SHREDDED");
        matcher.runOnce();
        assertEquals(0, w.count("SELECT count(*) FROM shelf_matches WHERE card_id = '" + card + "'"));
        assertEquals(0, w.count("SELECT count(*) FROM shelf_volume_index WHERE volume_node_id = '" + w.nodeId(v) + "'"));
    }

    @Test
    void oneNodeHoldsTheLeaseAndAStaleTokenIsRefused() throws SQLException {
        matcher.runOnce();
        ShelfMatcher other = new ShelfMatcher(db.ds, cluster, TYPES, "m2", TTL);
        assertFalse(other.runOnce().holder(), "m1 holds the lease");
        // m1's position was moved with a newer token than m1 now holds: m1 writes nothing
        w.exec("UPDATE work_queue SET payload = jsonb_set(payload, '{token}', '9999999') WHERE kind = 'shelf.match'");
        long before = w.count("SELECT (payload->>'position')::bigint FROM work_queue WHERE kind = 'shelf.match'");
        w.published(volume(CREDIT), 1, "{\"t\":\"policy\"}");
        assertFalse(matcher.runOnce().holder());
        assertEquals(before, w.count("SELECT (payload->>'position')::bigint FROM work_queue WHERE kind = 'shelf.match'"));
        w.exec("UPDATE work_queue SET payload = jsonb_set(payload, '{token}', '0') WHERE kind = 'shelf.match'");
        assertTrue(matcher.runOnce().holder());
        assertTrue(w.count("SELECT (payload->>'position')::bigint FROM work_queue WHERE kind = 'shelf.match'") > before);
    }

    @Test
    void aNewOntologyEditionThatChangesSubclassesProposesAVersion() throws SQLException {
        String typed = "{\"and\":[{\"under\":[\"ou=Risk,o=Bank\"]},{\"type\":\"" + LOAN + "\"}]}";
        v2 = false;
        UUID id = dynamic(typed);
        backfill();
        matcher.runOnce();
        assertEquals("ACTIVE", shelves.get(cara(), id).state());
        int before = shelves.get(cara(), id).version();
        // an Edition that changes nothing proposes nothing
        w.exec("INSERT INTO publication_log (kind, subject) VALUES ('ONTOLOGY_PUBLISHED', 'urn:o')");
        matcher.runOnce();
        assertEquals(before, shelves.get(cara(), id).version());
        // v2 puts Mortgage under Loan: a new PENDING version, compiled against v2, with its backfill queued
        v2 = true;
        try {
            w.exec("INSERT INTO publication_log (kind, subject) VALUES ('ONTOLOGY_PUBLISHED', 'urn:o')");
            matcher.runOnce();
            assertEquals(1, w.count("SELECT count(*) FROM shelf_versions WHERE shelf_id = '" + id + "' AND state = 'PENDING' AND tx_to IS NULL "
                    + "AND compiled_for = '{urn:o:v2}' AND created_by = 'cara'"));
            assertEquals(1, w.count("SELECT count(*) FROM work_queue WHERE kind = 'shelf.backfill' AND state = 'READY' AND payload->>'shelfId' = '" + id + "'"));
            assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.rule.recompile' AND target = '" + id + "' AND outcome = 'ALLOWED'"));
            assertEquals(1, w.count("SELECT count(*) FROM shelf_versions WHERE shelf_id = '" + id + "' AND state = 'ACTIVE' AND tx_to IS NULL AND version = " + before),
                    "readers keep the version they have until the backfill switches");
            backfill();
            assertEquals("ACTIVE", shelves.get(cara(), id).state());
            assertTrue(shelves.get(cara(), id).version() > before);
        } finally {
            v2 = false;
        }
    }

    @Test
    void aRecompileThatFailsIsQueuedAndTriedAgain() throws SQLException {
        String typed = "{\"and\":[{\"under\":[\"ou=Risk,o=Bank\"]},{\"type\":\"" + LOAN + "\"}]}";
        v2 = false;
        UUID id = dynamic(typed);
        backfill();
        matcher.runOnce();
        String queued = "SELECT count(*) FROM work_queue WHERE kind = 'shelf.recompile' AND partition_key = '" + id + "'";
        v2 = true;
        broken = true;
        try {
            w.exec("INSERT INTO publication_log (kind, subject) VALUES ('ONTOLOGY_PUBLISHED', 'urn:o')");
            matcher.runOnce();
            assertEquals(1, w.count(queued + " AND state = 'READY'"), "the failed recompile is queued, not lost");
            assertEquals(0, w.count("SELECT count(*) FROM shelf_versions WHERE shelf_id = '" + id + "' AND state = 'PENDING' AND tx_to IS NULL"));
            assertEquals(0, matcher.retryRecompiles(10), "not before its pause");
            broken = false;
            w.exec("UPDATE work_queue SET available_at = now() WHERE kind = 'shelf.recompile' AND state = 'READY'");
            assertTrue(matcher.retryRecompiles(100) >= 1);
            assertEquals(1, w.count(queued + " AND state = 'DONE'"));
            assertEquals(1, w.count("SELECT count(*) FROM shelf_versions WHERE shelf_id = '" + id + "' AND state = 'PENDING' AND tx_to IS NULL "
                    + "AND compiled_for = '{urn:o:v2}'"), "tried again, it proposes the version the Edition called for");
            backfill();
            assertEquals("ACTIVE", shelves.get(cara(), id).state());
        } finally {
            v2 = false;
            broken = false;
        }
    }

    @Test
    void aRecompileThatKeepsFailingIsGivenUpAudited() throws SQLException {
        v2 = false;
        UUID id = dynamic("{\"and\":[{\"under\":[\"ou=Risk,o=Bank\"]},{\"type\":\"" + LOAN + "\"}]}");
        try (java.sql.Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            ShelfRecompiler.requeue(c, id);
            ShelfRecompiler.requeue(c, id);
            c.commit();
            c.setAutoCommit(true);
        }
        String queued = "SELECT count(*) FROM work_queue WHERE kind = 'shelf.recompile' AND partition_key = '" + id + "'";
        assertEquals(1, w.count(queued), "queued once while one waits");
        w.exec("UPDATE work_queue SET available_at = now(), attempts = " + (ShelfRecompiler.MAX_ATTEMPTS - 1) + " WHERE kind = 'shelf.recompile' "
                + "AND partition_key = '" + id + "'");
        broken = true;
        try {
            assertTrue(matcher.retryRecompiles(100) >= 1);
        } finally {
            broken = false;
        }
        assertEquals(1, w.count(queued + " AND state = 'FAILED' AND error = 'The recompile failed again.'"));
        assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.rule.recompile' AND target = '" + id + "' AND outcome = 'FAILED'"));
        assertEquals(1, w.count("SELECT count(*) FROM shelf_versions WHERE shelf_id = '" + id + "' AND state = 'PENDING' AND tx_to IS NULL"),
                "the Shelf keeps the version it has");
    }

    /** Waits until {@code n} backends of this database wait for a lock. */
    static void untilWaiting(int n) throws Exception {
        for (int i = 0; i < 400; i++) {
            if (w.count("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'") >= n) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError(n + " backends never waited for a lock");
    }

    @Test
    void aRuleMadeWhileItsUnderMovesFollowsTheMoveInBothOrders() throws Exception {
        moveAgainstRule(false, 100);
    }

    @Test
    void aRuleHomedAtAMovingWingNeverDeadlocksTheMoveInBothOrders() throws Exception {
        moveAgainstRule(true, 100);
    }

    /**
     * A node move and a rule under it, {@code runs} times, the two orders alternating. With {@code wingHome} the Shelf is homed at a Wing
     * the move carries (its shelves row takes a key-share lock on that Wing's row, which the move updates). Moves stay inside Risk, so Cara
     * may name both places. The move first: the rule names the new paths, which it can only find if it waits for the move before it reads
     * anything. The rule first: it names the old paths, and its roots follow the move. Neither may end in a deadlock (40P01).
     */
    private static void moveAgainstRule(boolean wingHome, int runs) throws Exception {
        com.ash.suci.persistence.PgStacks stacks = new com.ash.suci.persistence.PgStacks(db.ds);
        PgDirectory dir = new PgDirectory(db.ds);
        for (int i = 0; i < runs; i++) {
            boolean moveFirst = i % 2 == 0;
            String tag = "X" + UUID.randomUUID().toString().substring(0, 8);
            CallNumber dest = RISK.child("ou", "T" + tag);
            dir.add(dest, NodeType.WING, "T" + tag);
            // what moves (a Stack, or a Wing holding it) from where to where
            CallNumber moving, movedTo, x, xAfter;
            if (wingHome) {
                moving = RISK.child("ou", "W" + tag);
                dir.add(moving, NodeType.WING, "W" + tag);
                x = moving.child("ou", tag);
                movedTo = dest.child("ou", "W" + tag);
                xAfter = movedTo.child("ou", tag);
            } else {
                x = RISK.child("ou", tag);
                moving = x;
                movedTo = dest.child("ou", tag);
                xAfter = movedTo;
            }
            dir.add(x, NodeType.STACK, tag);
            CallNumber vol = x.child("cn", "D");
            dir.add(vol, NodeType.VOLUME, "Doc");
            UUID volId = w.nodeId(vol), xId = w.nodeId(x);
            UUID card = w.published(vol, 1, "{\"t\":\"policy\"}");
            CallNumber under = moveFirst ? xAfter : x;
            CallNumber home = !wingHome ? RISK : moveFirst ? movedTo : moving;
            String rule = "{\"and\":[{\"under\":[\"" + under + "\"]},{\"meta\":{\"source\":\"collected\",\"key\":\"t\",\"op\":\"eq\",\"value\":\"policy\"}}]}";
            java.util.concurrent.CompletableFuture<UUID> made;
            java.util.concurrent.CompletableFuture<?> moved;
            try (java.sql.Connection gate = db.ds.getConnection()) {
                gate.setAutoCommit(false);
                try (java.sql.Statement st = gate.createStatement()) {
                    if (moveFirst) {
                        // the move takes the roots' lock, changes the rows above the Volume, then stops at the Volume's row
                        st.execute("SELECT 1 FROM library_nodes WHERE node_id = '" + volId + "' FOR UPDATE");
                    } else if (wingHome) {
                        // the rule stops right after its shelves row (a key-share lock on the Wing), at its first version's insert
                        st.execute("LOCK TABLE shelf_versions IN EXCLUSIVE MODE");
                    } else {
                        // the rule writes its roots under the shared lock, then stops reading catalog_cards
                        st.execute("LOCK TABLE catalog_cards IN ACCESS EXCLUSIVE MODE");
                    }
                }
                if (moveFirst) {
                    moved = java.util.concurrent.CompletableFuture.runAsync(() -> stacks.move(moving, movedTo, "cara"));
                    untilWaiting(1);
                    made = java.util.concurrent.CompletableFuture.supplyAsync(() -> dynamic(rule, home));
                } else {
                    made = java.util.concurrent.CompletableFuture.supplyAsync(() -> dynamic(rule, home));
                    untilWaiting(1);
                    moved = java.util.concurrent.CompletableFuture.runAsync(() -> stacks.move(moving, movedTo, "cara"));
                }
                untilWaiting(2);
                gate.commit();
            }
            String order = (moveFirst ? "move first" : "rule first") + (wingHome ? ", homed at the moving Wing" : "") + ", run " + i;
            UUID id;
            try {
                moved.get(30, java.util.concurrent.TimeUnit.SECONDS);
                id = made.get(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException e) {
                throw new AssertionError("the move or the rule failed (" + sqlState(e) + "): " + order, e);
            }
            assertEquals(1, w.count("SELECT count(*) FROM shelf_rule_roots r JOIN library_nodes n ON n.node_id = r.root_node_id WHERE r.shelf_id = '" + id
                    + "' AND r.root_node_id = '" + xId + "' AND r.root_path = n.ltree_path"), "the root is at the node's new path: " + order);
            assertEquals(1, w.count("SELECT count(*) FROM library_nodes WHERE node_id = '" + xId + "' AND ltree_path = '" + xAfter.ltree() + "'::ltree"),
                    "the node moved: " + order);
            if (wingHome) {
                assertEquals(1, w.count("SELECT count(*) FROM shelves WHERE shelf_id = '" + id + "' AND home_node_id = '" + w.nodeId(movedTo) + "'"),
                        "the Shelf's home is the moved Wing: " + order);
            }
            assertEquals(1, w.count("SELECT count(*) FROM work_queue WHERE kind = 'shelf.rematch' AND payload->>'nodeId' = '" + w.nodeId(movedTo) + "'"),
                    "the rematch row is always written: " + order);
            backfill();
            matcher.runOnce();
            assertTrue(matched(id, card), "every document under the node is matched: " + order);
        }
    }

    /** The SQLState under a failure, or "no SQLState". */
    private static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException q && q.getSQLState() != null) {
                return q.getSQLState();
            }
        }
        return "no SQLState";
    }
}
