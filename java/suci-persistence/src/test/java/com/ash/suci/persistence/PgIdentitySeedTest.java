// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.identity.UserProfile;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The development administrator, created once on an empty identity store, as Drishti's drishti-dev-admin. */
class PgIdentitySeedTest {

    static final List<String> ROLES = List.of("system-admin", "library-admin", "curator", "compliance-officer");
    static TestDatabase db;
    static PgIdentities ids;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        ids = new PgIdentities(db.ds);
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void fourNodesStartAtOnceAndExactlyOneSeedsTheAdmin() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<Boolean>> runs = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            runs.add(pool.submit(() -> ids.seedIfEmpty("suchi-dev-admin", "Sūci dev admin", "suchi-dev-admin123", ROLES)));
        }
        int created = 0;
        for (Future<Boolean> f : runs) {
            created += f.get() ? 1 : 0;
        }
        pool.shutdown();
        assertEquals(1, created);

        UserProfile admin = ids.verify("suchi-dev-admin", "suchi-dev-admin123").orElseThrow();
        assertEquals(ROLES.stream().sorted().toList(), admin.roles());
        assertTrue(admin.admin());
        assertTrue(admin.powers().containsAll(List.of("content.read", "content.curate", "role.assign", "cluster.operate", "change.approve")));
        assertTrue(ids.signsInWith("suchi-dev-admin", "suchi-dev-admin123"), "the published password: production refuses it");
        assertFalse(ids.seedIfEmpty("someone-else", "X", "another-long-password", ROLES), "never twice");
    }
}
