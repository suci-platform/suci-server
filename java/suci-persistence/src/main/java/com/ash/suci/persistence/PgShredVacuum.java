// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import javax.sql.DataSource;

/**
 * The {@code shred-vacuum} work (Sprint 11): passages deleted by a shred, or by turning search off, stay readable in dead rows and index entries
 * until PostgreSQL vacuums their tables. Every such deletion leaves a request in the work queue ({@code chunks_erase}); one vacuum answers all
 * that wait. A request is closed only after the vacuum, so a node that stops halfway leaves it to the next.
 *
 * <p>Sprint 14: forgetting a Librarian answer's sealed text (a shred, or retention) leaves the old row version, text and wrapped key included,
 * until a vacuum; {@code librarian_forget} and {@code librarian_expire} ask for one with {@code {"table": "librarian_answers"}} instead of a
 * Library, and that table is then vacuumed too.
 *
 * <p>Sprint 16: a shred deletes the card's diffs and notices and empties its ripple tasks; {@code ripple_forget} asks, through
 * {@code shred_vacuum_ask}, for {@code tasks}, {@code answer_notices}, {@code edition_diffs} and {@code edition_diff_items} by name, and those
 * named are vacuumed too.
 *
 * <p>Sprint 17: {@code records_forget} asks the same way for {@code dsar_hits}, {@code disposition_items}, {@code workflow_runs} and {@code tasks};
 * {@code librarian_forget} for {@code librarian_answer_passages}, whose hashes of a shredded Edition it empties (leakage v11 ruling 5).
 */
public final class PgShredVacuum {

    /** What VACUUM VERBOSE says of rows it had to keep. */
    private static final Pattern KEPT = Pattern.compile("(\\d+) are dead but not yet removable");
    private static final String LOCK = "hashtextextended('suci-shred-vacuum', 0)";
    /** The tables a request may name: a name from the queue is only ever looked up here, never put in a statement as it came. */
    private static final List<String> NAMED = List.of("librarian_answers", "tasks", "answer_notices", "edition_diffs", "edition_diff_items", "dsar_hits",
            "disposition_items", "workflow_runs", "librarian_answer_passages");

    private PgShredVacuum() {
    }

    /**
     * Vacuums for the requests waiting; returns how many it answered (0 also when another node is at it). A request waits while any
     * transaction is open that began before its deletion ended: until then a vacuum has to keep the rows.
     */
    public static int run(DataSource ds) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);                                      // VACUUM refuses to run in a transaction
            if (!locked(c)) {
                return 0;
            }
            try {
                List<Long> asked = new ArrayList<>();
                TreeSet<String> tables = new TreeSet<>(List.of("catalog_chunks", "chunk_vectors", "chunk_bits"));
                try (PreparedStatement ps = c.prepareStatement("WITH oldest AS (SELECT GREATEST((SELECT max(GREATEST(age(a.backend_xmin), age(a.backend_xid))) "
                        + "FROM pg_stat_activity a WHERE a.datname = current_database() OR a.datname IS NULL), "
                        + "(SELECT max(age(r.xmin)) FROM pg_replication_slots r), 0) AS age) "
                        + "SELECT q.work_id, format('chunk_index_p%s', lpad(p::text, 2, '0')), q.payload->>'table' FROM work_queue q CROSS JOIN oldest "
                        + "LEFT JOIN generate_series(0, 15) p ON q.payload->>'library' IS NOT NULL "
                        + "AND satisfies_hash_partition('chunk_index'::regclass, 16, p, (q.payload->>'library')::uuid) "
                        + "WHERE q.kind = 'shred-vacuum' AND q.state = 'READY' AND age((q.payload->>'xid')::xid8::xid) > oldest.age");
                        ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (!asked.contains(rs.getLong(1))) {
                            asked.add(rs.getLong(1));
                        }
                        if (rs.getObject(2) != null && rs.getString(2).startsWith("chunk_index_p") && !"chunk_index_p".equals(rs.getString(2))) {
                            tables.add(rs.getString(2));
                        }
                        int named = rs.getString(3) == null ? -1 : NAMED.indexOf(rs.getString(3));   // List.of refuses a null
                        if (named >= 0) {
                            tables.add(NAMED.get(named));           // the constant, never text from the queue in the statement
                        }
                    }
                }
                if (asked.isEmpty()) {
                    return 0;
                }
                try (Statement st = c.createStatement()) {
                    st.execute("VACUUM (VERBOSE, INDEX_CLEANUP ON) " + String.join(", ", tables));
                    long kept = 0;
                    for (SQLWarning w = st.getWarnings(); w != null; w = w.getNextWarning()) {
                        if (w.getSQLState() != null && !w.getSQLState().startsWith("00")) {        // e.g. not the owner: it skips the table and goes on
                            throw new SQLException(w.getMessage(), w.getSQLState());
                        }
                        Matcher m = KEPT.matcher(String.valueOf(w.getMessage()));
                        while (m.find()) {
                            kept += Long.parseLong(m.group(1));
                        }
                    }
                    if (kept > 0) {
                        return 0;                                       // PostgreSQL kept rows a snapshot still sees: the bytes are not gone yet, so ask again later
                    }
                }
                try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = 'DONE', attempts = attempts + 1, finished_at = now() WHERE work_id = ANY (?)")) {
                    ps.setArray(1, c.createArrayOf("bigint", asked.toArray()));
                    ps.executeUpdate();
                }
                return asked.size();
            } finally {
                try (Statement st = c.createStatement()) {
                    st.execute("SELECT pg_advisory_unlock(" + LOCK + ")");
                }
            }
        }
    }

    private static boolean locked(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT pg_try_advisory_lock(" + LOCK + ")")) {
            rs.next();
            return rs.getBoolean(1);
        }
    }
}
