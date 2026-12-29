// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import static com.ash.suci.shelves.ShelfWorld.rita;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The {@code shelf.expire} worker: a due row expires its Study Table once (audited), a row whose Study Table is not due finishes with nothing
 * closed, and the sweep closes a due Study Table that has no row.
 */
class ShelfExpiryTest {

    static ShelfTestDatabase db;
    static ShelfWorld w;
    static PgShelves shelves;
    static ShelfExpiry expiry;
    static final Duration TTL = Duration.ofMinutes(1);

    @BeforeAll
    static void build() throws SQLException {
        db = ShelfTestDatabase.create();
        w = new ShelfWorld(db.ds);
        shelves = new PgShelves(db.ds, "test", TypeExpander.NONE);
        expiry = new ShelfExpiry(db.ds, shelves, "n1");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static UUID table() {
        return shelves.create(rita(), new PgShelves.Draft("STUDY_TABLE", null, "T " + UUID.randomUUID(), null, "STATIC", null, 1)).id();
    }

    /** Makes the Study Table due now (a version row is only ever closed and written again). */
    static void due(UUID id) throws SQLException {
        w.exec("UPDATE shelf_versions SET tx_to = now() WHERE shelf_id = '" + id + "' AND tx_to IS NULL");
        w.exec("INSERT INTO shelf_versions (shelf_id, version, name, description, mode, expires_at, state, active_from, created_by) "
                + "SELECT shelf_id, version, name, description, mode, now() - interval '1 second', state, active_from, created_by FROM shelf_versions "
                + "WHERE shelf_id = '" + id + "' ORDER BY tx_from DESC LIMIT 1");
    }

    static long open(UUID id) throws SQLException {
        return w.count("SELECT count(*) FROM shelf_versions WHERE shelf_id = '" + id + "' AND tx_to IS NULL");
    }

    @Test
    void aDueRowExpiresItsStudyTableOnce() throws SQLException {
        UUID id = table();
        assertEquals(0, expiry.runDue(10, TTL), "the row waits for the expiry");
        due(id);
        w.exec("UPDATE work_queue SET available_at = now() WHERE kind = 'shelf.expire' AND payload->>'shelfId' = '" + id + "'");
        assertEquals(1, expiry.runDue(10, TTL));
        assertEquals(0, open(id));
        assertEquals(1, w.count("SELECT count(*) FROM work_queue WHERE kind = 'shelf.expire' AND payload->>'shelfId' = '" + id + "' AND state = 'DONE'"));
        assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.expire' AND target = '" + id + "' AND outcome = 'ALLOWED'"));
        assertEquals(0, expiry.runDue(10, TTL));
    }

    @Test
    void aRowWhoseStudyTableIsNotDueClosesNothing() throws SQLException {
        UUID id = table();
        w.exec("UPDATE work_queue SET available_at = now() WHERE kind = 'shelf.expire' AND payload->>'shelfId' = '" + id + "'");
        assertEquals(1, expiry.runDue(10, TTL));
        assertEquals(1, open(id), "its expiry is still ahead");
    }

    @Test
    void theSweepClosesADueStudyTableWithNoRow() throws SQLException {
        UUID id = table();
        w.exec("UPDATE work_queue SET state = 'DONE' WHERE kind = 'shelf.expire' AND payload->>'shelfId' = '" + id + "'");
        due(id);
        assertEquals(1, expiry.sweep());
        assertEquals(0, open(id));
    }
}
