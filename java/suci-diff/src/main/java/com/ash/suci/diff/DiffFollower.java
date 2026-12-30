// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.cluster.ClusterException;
import com.ash.suci.core.cluster.Lease;
import com.ash.suci.persistence.OutboxCursor;
import com.ash.suci.persistence.PgCluster;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Asks for the diff of each newly published Edition against the one before it (S16 §1: "at publish, a {@code diff.compute} job makes the
 * pair (previous, new)"), after the publish and never inside it: it follows {@code publication_log} by position through {@link OutboxCursor},
 * as the Shelves matcher does, under the {@value #LEASE} lease, so one node does it at a time and a row that commits late is never skipped.
 *
 * <ul>
 * <li>A PUBLISHED or RELEASED row of an Edition that has an earlier one asks for (earlier, new) with {@link DiffJob#request}: one row and
 * one job, however often asked. The earlier one is the newest lower version that was ever published or released and is not shredded.</li>
 * <li>A first Edition asks for nothing. Nothing about a shredded Edition is asked for (the schema refuses, and the request is dropped).</li>
 * <li>Its position, the gap it waits out and the lease token that last moved it are the payload of the one {@value #STATE_KIND} row in
 * {@code work_queue} (a kind no worker claims), written in the same transaction as the requests, so a crash repeats a batch and the
 * requests stay idempotent.</li>
 * </ul>
 * Only {@link #runOnce} touches the cursor, and it is synchronized.
 */
public final class DiffFollower {

    public static final String LEASE = "diff-follower";
    public static final String STATE_KIND = "diff.follow";
    static final int LIMIT = 500, MOST_STEPS = 20;

    private record Row(String kind, UUID card) {
    }

    private record State(long workId, long position, OutboxCursor.Pending pending, long token) {
    }

    private final DataSource ds;
    private final Cluster cluster;
    private final String node;
    private final Duration ttl;
    private final OutboxCursor<Row> cursor = new OutboxCursor<>("publication_log", "kind, card_id",
            rs -> new Row(rs.getString(2), rs.getObject(3, UUID.class)));

    public DiffFollower(DataSource ds, Cluster cluster, String node, Duration ttl) {
        this.ds = ds;
        this.cluster = cluster;
        this.node = node;
        this.ttl = ttl;
    }

    /** Takes or extends the lease and asks for the diffs of what has settled since the last run; how many rows it passed (-1: not the holder). */
    public synchronized int runOnce() {
        Optional<Lease> lease;
        try {
            lease = cluster.acquire(LEASE, node, ttl);
        } catch (ClusterException e) {
            return -1;
        }
        if (lease.isEmpty()) {
            cursor.reset();
            return -1;
        }
        int rows = 0;
        try {
            for (int i = 0; i < MOST_STEPS; i++) {
                int r = step(lease.get());
                rows += r;
                if (r < LIMIT) {
                    break;
                }
            }
        } catch (ClusterException e) {
            cursor.reset();
            return -1;
        } catch (SQLException e) {
            throw new IllegalStateException("The diff follower could not run.", e);
        }
        return rows;
    }

    /** Gives the lease up (a clean stop). */
    public void stop() {
        try {
            cluster.acquire(LEASE, node, ttl).ifPresent(cluster::release);
        } catch (RuntimeException ignored) {
            // stopping: the lease runs out by itself
        }
    }

    private int step(Lease lease) throws SQLException {
        State from;
        OutboxCursor.Step<Row> step;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);                                        // the log is read in autocommit, so a gap's barrier is taken at once
            from = state(c, false).orElse(null);
            long after = from == null ? start(c) : from.position();
            step = cursor.next(c, after, LIMIT, from == null ? null : from.pending());
            if (from == null) {
                from = new State(0, after, null, 0);
            }
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                PgCluster.fence(c, lease);
                State now = state(c, true).orElse(null);
                if (now != null && now.token() > lease.fencingToken()) {
                    throw new ClusterException("fenced: the diff follower was moved with a newer token");
                }
                if ((now == null && from.workId() != 0) || (now != null && now.position() != from.position())) {
                    c.rollback();                                          // moved under us: read again next time
                    return 0;
                }
                for (OutboxCursor.Entry<Row> e : step.rows()) {
                    if (e.row().card() != null && ("PUBLISHED".equals(e.row().kind()) || "RELEASED".equals(e.row().kind()))) {
                        ask(c, e.row().card());
                    }
                }
                long position = step.rows().isEmpty() ? from.position() : step.rows().getLast().position();
                save(c, now, position, step.pending(), lease.fencingToken());
                c.commit();
                return step.rows().size();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    /** The diff of the Edition against the one before it ({@link #previous}), asked for in the caller's transaction. */
    static void ask(Connection c, UUID card) throws SQLException {
        UUID previous = previous(c, card);
        if (previous == null) {
            return;                                                        // a first Edition: nothing to compare with
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT volume_node_id FROM catalog_cards WHERE card_id = ?")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    DiffJob.request(c, rs.getObject(1, UUID.class), previous, card);
                }
            }
        }
    }

    /**
     * The one pair rule of S16, shared by the diff follower and the ripple: the Edition before {@code card} is the newest earlier Edition of its
     * Volume that was ever published or released and is not shredded; null for a first Edition.
     */
    public static UUID previous(Connection c, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT (SELECT p.card_id FROM catalog_cards p WHERE p.volume_node_id = n.volume_node_id "
                + "AND p.version_num < n.version_num AND EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = p.card_id AND e.kind IN ('PUBLISHED', 'RELEASED')) "
                + "AND NOT EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = p.card_id AND e.kind = 'SHREDDED') ORDER BY p.version_num DESC LIMIT 1) "
                + "FROM catalog_cards n WHERE n.card_id = ?")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getObject(1, UUID.class) : null;
            }
        }
    }

    /** Where a follower with no recorded position starts: the log's first row. */
    private static long start(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(min(position) - 1, 0) FROM publication_log"); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static Optional<State> state(Connection c, boolean lock) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT work_id, (payload ->> 'position')::bigint, (payload ->> 'token')::bigint, "
                + "(payload #>> '{pending,position}')::bigint, (payload #>> '{pending,seenBy}')::bigint, (payload #>> '{pending,barrier}')::bigint "
                + "FROM work_queue WHERE kind = ? ORDER BY work_id LIMIT 1" + (lock ? " FOR UPDATE" : ""))) {
            ps.setString(1, STATE_KIND);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                Long pendingAt = (Long) rs.getObject(4);
                OutboxCursor.Pending pending = pendingAt == null ? null : new OutboxCursor.Pending(pendingAt, rs.getLong(5), (Long) rs.getObject(6));
                return Optional.of(new State(rs.getLong(1), rs.getLong(2), pending, rs.getLong(3)));
            }
        }
    }

    private static void save(Connection c, State now, long position, OutboxCursor.Pending pending, long token) throws SQLException {
        String p = "{\"position\":" + position + ",\"token\":" + token + (pending == null ? "" : ",\"pending\":{\"position\":" + pending.position()
                + ",\"seenBy\":" + pending.seenBy() + (pending.barrier() == null ? "" : ",\"barrier\":" + pending.barrier()) + "}") + "}";
        if (now == null) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload, state) VALUES (?, ?, ?::jsonb, 'READY')")) {
                ps.setString(1, STATE_KIND);
                ps.setString(2, STATE_KIND);
                ps.setString(3, p);
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET payload = ?::jsonb WHERE work_id = ?")) {
                ps.setString(1, p);
                ps.setLong(2, now.workId());
                ps.executeUpdate();
            }
        }
    }
}
