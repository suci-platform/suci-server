// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.persistence.Database;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.Optional;

/**
 * A node that does nothing but backfill, for {@link ShelfProofTest} to kill: it says {@code claimed} after its claim and {@code batch
 * <outcome>} after each batch it ran (MORE or ACTIVE: committed), one line each, flushed at once. Arguments: database URL, user, password,
 * node id, batch size. Leaves when there is no backfill left.
 */
public final class ShelfBackfillChild {

    private ShelfBackfillChild() {
    }

    public static void main(String[] args) throws InterruptedException {
        Duration ttl = Duration.ofMillis(300);
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(args[0], args[1], args[2], 2), "shelf-proof-child")) {
            ShelfBackfill b = new ShelfBackfill(ds, TypeExpander.NONE, args[3], Integer.parseInt(args[4]));
            // the killed node's claim must run out before this one may take the work over
            for (int idle = 0; idle < 200; idle++) {
                Optional<ShelfBackfill.Claim> claim = b.claim(ttl);
                if (claim.isEmpty()) {
                    Thread.sleep(50);
                    continue;
                }
                say("claimed");
                RuleSql.Compiled rule = b.compile(claim.get());
                ShelfBackfill.Outcome o;
                do {
                    o = b.batch(claim.get(), rule, ttl);
                    say("batch " + o);
                } while (o == ShelfBackfill.Outcome.MORE);
                say("done " + o);
                return;
            }
            say("nothing");
        }
    }

    /** One line, flushed: the test reads each as soon as it is written, and a kill must not lose a line already said. */
    private static void say(String line) {
        System.out.println(line);
        System.out.flush();
    }
}
