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

    /**
     * With {@code enable_material} off too (R2): the inner side of a join is then read again for each outer row, so the planner probes it by
     * the outer row's key (a document, a passage) rather than scanning it once by the Library. The primary key of {@code chunk_index} is
     * {@code (chunk_id, library_id)}, so a scan "by the Library" walks the whole partition's key, hidden rows included (seen at test scale:
     * a whole-Library reader's lanes took 0.18 ms longer with hidden rows in its partition).
     */
    static final String SETTINGS = "SET LOCAL plan_cache_mode = force_custom_plan; SET LOCAL enable_seqscan = off; SET LOCAL enable_hashjoin = off; "
            + "SET LOCAL enable_mergejoin = off; SET LOCAL enable_material = off; SET LOCAL max_parallel_workers_per_gather = 0";

    private PlanGuard() {
    }

    /** For a search as of a time: custom plans and one process only. Its reads are by the Editions mapped from the scope, keyed. */
    static final String PAST = "SET LOCAL plan_cache_mode = force_custom_plan; SET LOCAL enable_seqscan = on; SET LOCAL enable_hashjoin = on; "
            + "SET LOCAL enable_mergejoin = on; SET LOCAL enable_material = on; SET LOCAL max_parallel_workers_per_gather = 0";

    /** Applies the guard to the connection's current transaction. */
    static void apply(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(SETTINGS);
        }
    }

    /**
     * For the next statement only, then {@link #indexScans}: the words "stop" branches. With sequential scans off and a {@code LIMIT}, the
     * planner walked a whole partition's primary key, filtering by {@code lex @@}, hidden rows included (1.8 s p95 DENY-heavy at 1M); with
     * index scans off too, only the bitmap of {@code GIN (lang_group, lex)} is left.
     */
    static void bitmapOnly(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("SET LOCAL enable_indexscan = off; SET LOCAL enable_indexonlyscan = off");
        }
    }

    /**
     * For the next statement only, then {@link #bitmapScans}: the words "scope" route. Its documents are known, and their rows are read by
     * document; with bitmap scans on, statistics that count hidden rows could choose the partition's GIN instead, reading every match in it,
     * hidden ones included (seen at test scale: the plan changed between two worlds differing only in hidden rows). A GIN index has no plain
     * index scan, so without bitmap scans only the document key is left.
     */
    static void byDocument(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("SET LOCAL enable_bitmapscan = off");
        }
    }

    /** Bitmap scans again, after {@link #byDocument}. */
    static void bitmapScans(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("SET LOCAL enable_bitmapscan = on");
        }
    }

    /** Index scans again, after {@link #bitmapOnly}. */
    static void indexScans(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("SET LOCAL enable_indexscan = on; SET LOCAL enable_indexonlyscan = on");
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
