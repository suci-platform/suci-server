// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Indexing again: what the sweep finds and what it leaves alone, two writers of one Edition, and the vacuum after passages are deleted for good.
 */
class ReindexTest {

    static TestDatabase db;
    static int volumes;

    @BeforeEach
    void build() throws SQLException {
        db = TestDatabase.create();                                 // one each: the sweep looks at every Edition there is
        new PgDirectory(db.ds).add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        new PgDirectory(db.ds).add(CallNumber.parse("ou=W,o=Bank"), NodeType.WING, "W");
        new PgDirectory(db.ds).add(CallNumber.parse("ou=S,ou=W,o=Bank"), NodeType.STACK, "S");
        try (Connection c = open()) {
            run(c, "INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        }
    }

    @AfterEach
    void drop() throws SQLException {
        db.close();
    }

    static Connection open() throws SQLException {
        Connection c = db.raw();
        run(c, "SET search_path = suci");
        return c;
    }

    static String one(Connection c, String sql) throws SQLException {
        return ChunkIndexTest.one(c, sql);
    }

    static void run(Connection c, String sql) throws SQLException {
        ChunkIndexTest.run(c, sql);
    }

    static String volume(Connection c) throws SQLException {
        CallNumber cn = CallNumber.parse("cn=R" + volumes++ + ",ou=S,ou=W,o=Bank");
        new PgDirectory(db.ds).add(cn, NodeType.VOLUME, "R");
        return one(c, "SELECT node_id::text FROM library_nodes WHERE call_number = '" + cn + "'");
    }

    static String published(Connection c, String vol) throws SQLException {
        String card = ChunkIndexTest.edition(c, vol, null, null);
        ChunkIndexTest.event(c, card, "PUBLISHED");
        return card;
    }

    static String queued(Connection c, String kind) throws SQLException {
        return one(c, "SELECT coalesce(string_agg(partition_key, ',' ORDER BY work_id), '') FROM work_queue WHERE kind = '" + kind + "' AND state = 'READY'");
    }

    static List<PgChunks.Row> rows(String text) {
        return List.of(new PgChunks.Row(0, "TEXT", "en", "", "char=0,1", 1, text, "1", text, null, List.of(text, "it's", "back\\slash")));
    }

    static String ids(Connection c, String card) throws SQLException {
        return one(c, "SELECT string_agg(chunk_id::text, ',' ORDER BY ordinal) FROM catalog_chunks WHERE card_id = '" + card + "'");
    }

    @Test
    void theSweepQueuesOnceWhatIsMissingOrOldAndNothingShreddedHiddenOrSwitchedOff() throws SQLException {
        try (Connection c = open()) {
            String missing = published(c, volume(c)), old = published(c, volume(c)), noVectors = published(c, volume(c)), shredded = published(c, volume(c));
            String superseding = volume(c), before = published(c, superseding), draft = ChunkIndexTest.edition(c, volume(c), null, null), offVolume = volume(c);
            String off = published(c, offVolume);
            published(c, superseding);
            run(c, "UPDATE chunk_state SET vectors_of = embed_model_used()");
            ChunkIndexTest.event(c, shredded, "SHREDDED");
            run(c, "DELETE FROM chunk_state WHERE card_id IN ('" + String.join("','", missing, shredded, before, draft, off) + "')");
            run(c, "INSERT INTO search_off (node_id, set_by, reason) VALUES ('" + offVolume + "', 'u', 'r')");
            run(c, "DELETE FROM work_queue");
            run(c, "UPDATE chunk_state SET version = '0' WHERE card_id = '" + old + "'");
            run(c, "UPDATE chunk_state SET vectors_of = NULL WHERE card_id = '" + noVectors + "'");
            assertEquals(2, PgReindex.sweep(db.ds, "1", false, 10));
            assertEquals(missing + "," + old, queued(c, "reindex"), "the newest last: it is taken first");
            assertEquals("", queued(c, "embed"), "no worker is named");
            assertEquals(1, PgReindex.sweep(db.ds, "1", true, 10));
            assertEquals(noVectors, queued(c, "embed"));
            assertEquals(0, PgReindex.sweep(db.ds, "1", true, 10), "each once");
            assertEquals(0, PgReindex.sweep(db.ds, "9", true, 3), "and no more than fit");
            run(c, "UPDATE work_queue SET state = 'FAILED', finished_at = now()");
            assertEquals(0, PgReindex.sweep(db.ds, "1", true, 10), "a failed one waits");
            run(c, "UPDATE work_queue SET finished_at = now() - interval '2 hours'");
            assertEquals(3, PgReindex.sweep(db.ds, "1", true, 10));
            assertEquals("3", one(c, "SELECT count(*) FROM work_queue"), "and leaves no trail of failures");
        }
    }

    @Test
    void nodesOfTwoReleasesDoNotUndoEachOther() throws SQLException {
        try (Connection c = open()) {
            published(c, volume(c));
            run(c, "UPDATE chunk_state SET vectors_of = embed_model_used()");
            run(c, "INSERT INTO cluster_members (node_id, address, version) VALUES ('a', 'x', '1.0'), ('b', 'y', '1.1')");
            try {
                assertEquals(0, PgReindex.sweep(db.ds, "2", true, 1));
            } finally {
                run(c, "DELETE FROM cluster_members");
            }
            assertEquals(1, PgReindex.sweep(db.ds, "2", true, 1), "once all run the new one");
        }
    }

    @Test
    void theSamePassagesStayAndTwoWritersOfOneEditionTakeTurns() throws Exception {
        try (Connection a = open(); Connection b = open(); Connection see = open(); var pool = Executors.newSingleThreadExecutor()) {
            String card = published(a, volume(a));
            UUID id = UUID.fromString(card);
            assertTrue(PgChunks.write(a, id, rows("one"), "1"));
            String were = ids(a, card);
            assertFalse(PgChunks.write(a, id, rows("one"), "1"));
            assertEquals(were, ids(a, card));
            a.setAutoCommit(false);
            b.setAutoCommit(false);
            assertTrue(PgChunks.write(a, id, rows("two"), "1"));
            var second = pool.submit((Callable<Boolean>) () -> {
                boolean changed = PgChunks.write(b, id, rows("two"), "1");
                b.commit();
                return changed;
            });
            long until = System.nanoTime() + 5_000_000_000L;
            while (!"1".equals(one(see, "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'"))) {
                assertTrue(System.nanoTime() < until, "the second writer waits");
                Thread.sleep(10);
            }
            a.commit();
            assertFalse(second.get(), "and finds the work done");
            assertNotEquals(were, ids(see, card));
            assertEquals(ids(see, card), one(see, "SELECT string_agg(chunk_id::text, ',') FROM chunk_index JOIN catalog_cards cc USING (card_no) WHERE cc.card_id = '" + card + "'"));
        }
    }

    @Test
    void newWorkGoesBeforeTheBacklog() throws SQLException {
        try (Connection c = open()) {
            UUID first = UUID.randomUUID(), last = UUID.randomUUID();
            PgDock.enqueueJob(c, "embed", first);
            PgDock.enqueueJob(c, "embed", last);
            PgDock dock = new PgDock(db.ds);
            assertTrue(dock.claim("n", Duration.ofMinutes(1), List.of("embed"), true).orElseThrow().payloadJson().contains(last.toString()));
            assertTrue(dock.claim("n", Duration.ofMinutes(1), List.of("embed"), true).orElseThrow().payloadJson().contains(first.toString()));
        }
    }

    @Test
    void aRenamedVolumeIsQueuedWhereSearchIsOnAndAPlainMoveOnlyWhatHasNoPassages() throws SQLException {
        try (Connection c = open()) {
            PgDirectory dir = new PgDirectory(db.ds);
            dir.add(CallNumber.parse("ou=Wa,ou=W,o=Bank"), NodeType.STACK, "Wa");
            dir.add(CallNumber.parse("ou=Wb,ou=W,o=Bank"), NodeType.STACK, "Wb");
            dir.add(CallNumber.parse("cn=M,ou=Wa,ou=W,o=Bank"), NodeType.VOLUME, "M");
            String vol = one(c, "SELECT node_id::text FROM library_nodes WHERE call_number = 'cn=M,ou=Wa,ou=W,o=Bank'"), card = published(c, vol);
            PgStacks stacks = new PgStacks(db.ds);
            stacks.move(CallNumber.parse("cn=M,ou=Wa,ou=W,o=Bank"), CallNumber.parse("cn=M,ou=Wb,ou=W,o=Bank"), "u");
            assertEquals("", queued(c, "reindex"), "nothing in its passages changed");
            stacks.move(CallNumber.parse("cn=M,ou=Wb,ou=W,o=Bank"), CallNumber.parse("cn=N,ou=Wb,ou=W,o=Bank"), "u");
            assertEquals(card, queued(c, "reindex"), "its name is among the terms");
            run(c, "DELETE FROM work_queue");
            run(c, "INSERT INTO search_off (node_id, set_by, reason) SELECT node_id, 'u', 'r' FROM library_nodes WHERE display_name = 'Wa'");
            stacks.move(CallNumber.parse("cn=N,ou=Wb,ou=W,o=Bank"), CallNumber.parse("cn=N,ou=Wa,ou=W,o=Bank"), "u");
            assertEquals("", queued(c, "reindex"));
            assertEquals(null, ids(c, card));
            assertEquals(0, PgReindex.sweep(db.ds, "1", true, 10));
            stacks.move(CallNumber.parse("cn=N,ou=Wa,ou=W,o=Bank"), CallNumber.parse("cn=N,ou=Wb,ou=W,o=Bank"), "u");
            assertEquals(card, queued(c, "reindex"), "moved out");
        }
    }

    @Test
    void manyDeletionsGetOneVacuumOnceNobodyCanSeeTheRows() throws SQLException {
        String partitions = "SELECT count(*) FROM pg_stat_user_tables WHERE relname LIKE 'chunk_index_p%' AND vacuum_count > 0";
        String done = "SELECT vacuum_count FROM pg_stat_user_tables WHERE relname = 'catalog_chunks'";
        try (Connection c = open(); Connection reader = open(); Connection other = open()) {
            List<String> cards = List.of(published(c, volume(c)), published(c, volume(c)), published(c, volume(c)));
            assertEquals(0, PgShredVacuum.run(db.ds), "nothing asked");
            reader.setAutoCommit(false);
            reader.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            one(reader, "SELECT count(*) FROM catalog_chunks");
            for (String card : cards) {
                PgEditionKeys.eraseDerived(c, List.of(UUID.fromString(card)));
                assertEquals(null, ids(c, card));
            }
            assertEquals(0, PgShredVacuum.run(db.ds), "a reader can still see the rows");
            reader.commit();
            run(other, "SELECT pg_advisory_lock(hashtextextended('suci-shred-vacuum', 0))");
            assertEquals(0, PgShredVacuum.run(db.ds), "another node is at it");
            run(other, "SELECT pg_advisory_unlock(hashtextextended('suci-shred-vacuum', 0))");
            assertEquals(3, PgShredVacuum.run(db.ds));
            assertEquals(0, PgShredVacuum.run(db.ds));
            run(c, "SELECT pg_stat_clear_snapshot()");
            assertEquals("1", one(c, done), "one for all three");
            assertEquals("1", one(c, partitions), "and only the Library's partition");
            assertEquals("t", one(c, "SELECT pg_try_advisory_lock(hashtextextended('suci-shred-vacuum', 0))"), "the lock was given back");
        }
    }
}
