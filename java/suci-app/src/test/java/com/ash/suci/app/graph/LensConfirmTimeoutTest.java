// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.LensRouter;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** A confirm statement that is blocked gives up after its time limit, and confirms nothing. */
class LensConfirmTimeoutTest {

    @Test
    void aBlockedConfirmGivesUpAndConfirmsNothing() throws Exception {
        try (LensWorld w = new LensWorld(1, 1, 1, 4)) {
            long epoch;
            try (Connection c = w.ds.getConnection(); Statement st = c.createStatement();
                    var rs = st.executeQuery("SELECT 0, " + LensReads.CONFIRM_HEADS)) {
                rs.next();
                epoch = rs.getLong(4);
            }
            Instant now = Instant.now();
            var rule = new GraphScope.Rule.Subtrees(List.of(LensWorld.BANK), List.of(), now, now, Set.of(GraphTier.values()), null);
            var answers = List.of(new LensRouter.Answer(List.of(), false, Set.of(), Long.MAX_VALUE, Long.MAX_VALUE, null, epoch));
            assertTrue(LensReads.CONFIRM.confirm(w.ds, rule, answers), "unblocked, the answer is confirmed");
            try (Connection c = w.ds.getConnection(); Statement st = c.createStatement()) {
                c.setAutoCommit(false);
                st.execute("LOCK TABLE graph_outbox IN ACCESS EXCLUSIVE MODE");
                assertFalse(assertTimeoutPreemptively(Duration.ofSeconds(LensReads.CONFIRM_SECONDS + 8), () -> LensReads.CONFIRM.confirm(w.ds, rule, answers)),
                        "blocked, nothing is confirmed");
                c.rollback();
            }
            assertTrue(LensReads.CONFIRM.confirm(w.ds, rule, answers), "released, it is confirmed again");
        }
    }
}
