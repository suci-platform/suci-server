// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.cluster.ClusterException;
import com.ash.suci.core.cluster.Lease;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphWriter;
import com.ash.suci.persistence.PgCluster;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Feeds a graph store that is not in the catalogue's transaction from {@code graph_outbox} (ADR-020, §8.16). Only the holder of the
 * {@code graph-writer} lease runs it; every batch is one transaction that holds a share lock on the lease row, so the lease cannot change
 * hands under it, and it advances {@code graph_positions} only while its fencing token is the newest recorded.
 *
 * <p><b>Order and the late commit.</b> Positions are taken before commit, so a lower position can commit after a higher one. The relay
 * reads only rows whose transaction is older than every transaction still running ({@code tx_id < pg_snapshot_xmin(pg_current_snapshot())}).
 * That alone is not enough: a transaction may get its transaction id before another and its outbox position after it, so a committed
 * row can be older than a running one while a lower position is still on its way. So the relay also demands that positions are
 * contiguous. A gap is waited out until every transaction that was running when the gap was first seen has ended; a gap that is still
 * there then is a rolled-back transaction's, and is passed over.
 *
 * <p><b>Once.</b> The store records each change id it has applied and skips repeats, so the one window left (applied, then this node dies
 * before recording the position) re-sends changes the store ignores; the successor resumes from the recorded position.
 */
public final class GraphOutboxRelay {

    public static final String LEASE = "graph-writer";
    private static final Logger LOG = LoggerFactory.getLogger(GraphOutboxRelay.class);

    /** What one run did. {@code holder} is false when another node holds the lease (or this node just lost it). */
    public record Run(boolean holder, int applied, long position) {
    }

    private final DataSource ds;
    private final Cluster cluster;
    private final GraphWriter writer;
    private final String provider;
    private final String nodeId;
    private final int batch;
    private final Duration ttl;
    // The gap being waited out: its position and the transaction id that settles it (every transaction below it has ended). They are
    // kept together so that a barrier taken for one gap is never used to pass another.
    private Long gapPosition;
    private Long gapBarrier;
    // A row that cannot be decoded is not passed over (the store would silently miss a change): the relay stops just before it, says so
    // once as an alert, and keeps the normal cadence instead of failing every tick.
    static final int UNREADABLE_ALERT_AFTER = 3;
    private Long unreadablePosition;
    private int unreadableAttempts;

    /** @param provider the configured graph provider's name; the PostgreSQL one is written in the catalogue's transaction, so the relay does nothing for it */
    public GraphOutboxRelay(DataSource ds, Cluster cluster, GraphWriter writer, String provider, String nodeId, int batch, Duration ttl) {
        this.ds = ds;
        this.cluster = cluster;
        this.writer = writer;
        this.provider = provider;
        this.nodeId = nodeId;
        this.batch = batch;
        this.ttl = ttl;
    }

    public boolean enabled() {
        return !"postgres".equals(provider) && writer != null;
    }

    /** Takes or extends the lease and applies one batch. */
    public synchronized Run runOnce() {
        if (!enabled()) {
            return new Run(false, 0, 0);
        }
        Optional<Lease> lease = cluster.acquire(LEASE, nodeId, ttl);
        if (lease.isEmpty()) {
            clearGap();
            return new Run(false, 0, 0);
        }
        try {
            return runOnce(lease.get());
        } catch (ClusterException e) {
            LOG.warn("graph relay: {}", e.getMessage());
            clearGap();
            return new Run(false, 0, 0);
        }
    }

    /** Gives the lease up (a clean stop): the successor does not wait for it to expire. */
    public synchronized void stop() {
        if (enabled()) {
            cluster.acquire(LEASE, nodeId, ttl).ifPresent(cluster::release);
        }
    }

    /**
     * One batch under {@code lease}. A lease that is no longer the current one (or a token older than the one that last advanced the
     * positions) is refused with {@link ClusterException} before anything is read or applied.
     */
    public synchronized Run runOnce(Lease lease) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                PgCluster.fence(c, lease);
                long last;
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO graph_positions (provider) VALUES (?) ON CONFLICT DO NOTHING")) {
                    ps.setString(1, provider);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = c.prepareStatement("SELECT position, fencing_token FROM graph_positions WHERE provider = ? FOR UPDATE")) {
                    ps.setString(1, provider);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        last = rs.getLong(1);
                        if (rs.getLong(2) > lease.fencingToken()) {
                            throw new ClusterException("fenced: the positions were advanced with token " + rs.getLong(2) + ", newer than " + lease.fencingToken());
                        }
                    }
                }
                long[] before = snapshot(c);
                List<Row> rows = read(c, last);
                List<Row> send = new ArrayList<>();
                long expected = last + 1;
                boolean gapSeen = false;
                for (Row r : rows) {
                    if (r.position != expected) {
                        gapSeen = true;
                        if (gapPosition == null || gapPosition != expected) {
                            gapPosition = expected;
                            gapBarrier = snapshot(c)[1];
                            break;
                        }
                        if (before[0] < gapBarrier) {
                            break;
                        }
                        clearGap();
                        gapSeen = false;
                    }
                    send.add(r);
                    expected = r.position + 1;
                }
                if (!gapSeen) {
                    clearGap();
                }
                List<GraphChange> changes = new ArrayList<>();
                List<Row> decoded = new ArrayList<>();
                for (Row r : send) {
                    GraphChange ch;
                    try {
                        ch = OutboxBodies.decode(r.changeId, r.kind, r.graphIri, r.body);
                    } catch (RuntimeException e) {
                        unreadable(r, e);
                        break;
                    }
                    decoded.add(r);
                    if (ch != null) {
                        changes.add(ch);
                    }
                }
                if (decoded.size() == send.size()) {
                    unreadablePosition = null;
                    unreadableAttempts = 0;
                }
                send = decoded;
                long upTo = send.isEmpty() ? last : send.getLast().position;
                if (!send.isEmpty()) {
                    try {
                        writer.apply(changes, new GraphPosition(upTo), lease.fencingToken());
                    } catch (GraphException e) {
                        if (e.kind() == GraphException.Kind.FENCED) {
                            throw new ClusterException("fenced: the graph store refused token " + lease.fencingToken() + ": " + e.getMessage(), e);
                        }
                        throw e;
                    }
                }
                try (PreparedStatement ps = c.prepareStatement("UPDATE graph_positions SET position = ?, fencing_token = ?, updated_at = now() "
                        + "WHERE provider = ? AND fencing_token <= ?")) {
                    ps.setLong(1, upTo);
                    ps.setLong(2, lease.fencingToken());
                    ps.setString(3, provider);
                    ps.setLong(4, lease.fencingToken());
                    if (ps.executeUpdate() != 1) {
                        throw new ClusterException("fenced: the positions were taken by a newer token than " + lease.fencingToken());
                    }
                }
                c.commit();
                return new Run(true, changes.size(), upTo);
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("graph relay storage failed: " + e.getMessage(), e);
        }
    }

    /** The position of an outbox row the relay cannot decode and is held before, or null. */
    public synchronized Long unreadablePosition() {
        return unreadablePosition;
    }

    private void clearGap() {
        gapPosition = null;
        gapBarrier = null;
    }

    private void unreadable(Row r, RuntimeException e) {
        if (unreadablePosition == null || unreadablePosition != r.position) {
            unreadablePosition = r.position;
            unreadableAttempts = 0;
        }
        unreadableAttempts++;
        if (unreadableAttempts == UNREADABLE_ALERT_AFTER) {
            LOG.error("ALERT graph relay: the outbox change at position {} (change {}) cannot be read after {} attempts; the graph store is held "
                    + "at position {} until it is repaired: {}", r.position, r.changeId, unreadableAttempts, r.position - 1, e.getMessage());
        } else if (unreadableAttempts < UNREADABLE_ALERT_AFTER) {
            LOG.warn("graph relay: the outbox change at position {} (change {}) cannot be read: {}", r.position, r.changeId, e.getMessage());
        }
    }

    /** {xmin, xmax} of a fresh snapshot: everything below xmin has ended; everything below xmax has begun. */
    private static long[] snapshot(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT pg_snapshot_xmin(pg_current_snapshot())::text, pg_snapshot_xmax(pg_current_snapshot())::text")) {
            rs.next();
            return new long[] {Long.parseLong(rs.getString(1)), Long.parseLong(rs.getString(2))};
        }
    }

    private record Row(long position, String changeId, String kind, String graphIri, byte[] body) {
    }

    private List<Row> read(Connection c, long after) throws SQLException {
        List<Row> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT position, change_id, kind, graph_iri, body FROM graph_outbox "
                + "WHERE position > ? AND tx_id < pg_snapshot_xmin(pg_current_snapshot()) ORDER BY position LIMIT ?")) {
            ps.setLong(1, after);
            ps.setInt(2, batch);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBytes(5)));
                }
            }
        }
        return out;
    }
}
