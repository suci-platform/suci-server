// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * The plan guard every search lane's statements run under (S11 search speed §7). A plan chosen from table statistics is chosen partly from
 * hidden rows, and its time then follows them: in a small Library the planner prefers to scan a whole table or partition, reading rows the
 * reader cannot see. So the plan is made from the bound values every time, by key, and serially. {@code SET LOCAL} only: the settings end with
 * the transaction, and no session or role setting is changed. They are penalties, not prohibitions; the plan-shape tests check what results.
 */
final class PlanGuard {

    static final String SETTINGS = "SET LOCAL plan_cache_mode = force_custom_plan; SET LOCAL enable_seqscan = off; SET LOCAL enable_hashjoin = off; "
            + "SET LOCAL enable_mergejoin = off; SET LOCAL max_parallel_workers_per_gather = 0";

    private PlanGuard() {
    }

    /** For a search as of a time: custom plans and one process only. Its reads are by the Editions mapped from the scope, keyed. */
    static final String PAST = "SET LOCAL plan_cache_mode = force_custom_plan; SET LOCAL max_parallel_workers_per_gather = 0";

    /** Applies the guard to the connection's current transaction. */
    static void apply(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(SETTINGS);
        }
    }

    /**
     * The guard for a search of now ({@link #apply}), or for one as of a time: there the planner methods stay on, as before S11 speed 2, because
     * with them off an as-of read of 2,000 documents went from about 1 s to 4.5 s p95 at 1M (bench). Its statements read the Editions the
     * reader would have seen, by key, and nothing else.
     */
    static void apply(Connection c, boolean now) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(now ? SETTINGS : PAST);
        }
    }
}
