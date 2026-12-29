// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.cluster.ClusterException;
import com.ash.suci.core.cluster.Lease;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphWriter;
import com.ash.suci.persistence.OutboxCursor;
import com.ash.suci.persistence.PgCluster;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Feeds a graph store that is not in the catalogue's transaction from {@code graph_outbox} (ADR-020, §8.16). Only the holder of the
 * {@code graph-writer} lease runs it; every batch is one transaction that holds a share lock on the lease row, so the lease cannot change
 * hands under it, and it advances {@code graph_positions} only while its fencing token is the newest recorded.
 *
 * <p><b>Order and the late commit.</b> Positions are taken before commit, so a lower position can commit after a higher one: the relay
 * reads through an {@link OutboxCursor}, which passes only settled rows in contiguous positions and waits out a gap until it is proven to
 * be a rolled-back transaction's.
 *
 * <p><b>Once.</b> The one window left is applied, then this node dies before recording the position: the store is then ahead of
 * {@code graph_positions}. When the store can say its own position (an external store keeps it beside its data, Sprint 12 gate), the
 * successor cuts each batch at it: changes the store's position covers are recorded as delivered and never sent again (a blank node
 * inserted twice would be two nodes, and a shredded Edition's statements would come back until its DropGraph ran again).
 */
public final class GraphOutboxRelay {

    public static final String LEASE = "graph-writer";
    private static final Logger LOG = LoggerFactory.getLogger(GraphOutboxRelay.class);

    /** What one run did. {@code holder} is false when another node holds the lease (or this node just lost it). */
    public record Run(boolean holder, int applied, long position) {
    }

    private final DataSource ds;
    private final Cluster cluster;
    private final Supplier<GraphWriter> writer;
    private final Supplier<GraphPosition> storePosition;
    private final String provider;
    private final String nodeId;
    private final int batch;
    private final Duration ttl;
    private final OutboxCursor<Row> cursor = new OutboxCursor<>("graph_outbox", "change_id, kind, graph_iri, body",
            rs -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBytes(5)));
    // A row that cannot be decoded is not passed over (the store would silently miss a change): the relay stops just before it, says so
    // once as an alert, and keeps the normal cadence instead of failing every tick.
    static final int UNREADABLE_ALERT_AFTER = 3;
    private Long unreadablePosition;
    private int unreadableAttempts;

    /** @param provider the configured graph provider's name; the PostgreSQL one is written in the catalogue's transaction, so the relay does nothing for it */
    public GraphOutboxRelay(DataSource ds, Cluster cluster, GraphWriter writer, String provider, String nodeId, int batch, Duration ttl) {
        this(ds, cluster, writer == null ? (Supplier<GraphWriter>) null : () -> writer, provider, nodeId, batch, ttl);
    }

    /**
     * @param writer the store's writer, asked for at each run (Sprint 12: the node's one store, opened on first use by GraphStores, so a node
     *               starts while its store is unreachable); it may answer null when there is nothing to relay to
     */
    public GraphOutboxRelay(DataSource ds, Cluster cluster, Supplier<GraphWriter> writer, String provider, String nodeId, int batch, Duration ttl) {
        this(ds, cluster, writer, null, provider, nodeId, batch, ttl);
    }

    /**
     * @param storePosition the store's own record of the position it has applied (asked before a batch is sent; null, or answering null:
     *                      the store cannot say, and every batch is sent from the catalogue's position)
     */
    public GraphOutboxRelay(DataSource ds, Cluster cluster, Supplier<GraphWriter> writer, Supplier<GraphPosition> storePosition, String provider,
            String nodeId, int batch, Duration ttl) {
        this.storePosition = storePosition;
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
        if (!enabled() || writer.get() == null) {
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
                List<Row> send = new ArrayList<>();
                for (OutboxCursor.Entry<Row> e : cursor.next(c, last, batch)) {
                    send.add(e.row());
                }
                // the changes, one per decoded row (null: nothing left to send, an erased body)
                List<GraphChange> perRow = new ArrayList<>();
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
                    perRow.add(ch);
                }
                if (decoded.size() == send.size()) {
                    unreadablePosition = null;
                    unreadableAttempts = 0;
                }
                send = decoded;
                long upTo = send.isEmpty() ? last : send.getLast().position;
                // the store applied what its own position covers before that position was recorded here (its last holder died in between):
                // recorded as delivered, never sent again
                long ahead = send.isEmpty() || storePosition == null ? last : storeAt();
                List<GraphChange> changes = new ArrayList<>();
                List<Row> toSend = new ArrayList<>();
                for (int i = 0; i < send.size(); i++) {
                    if (send.get(i).position > ahead) {
                        toSend.add(send.get(i));
                        if (perRow.get(i) != null) {
                            changes.add(perRow.get(i));
                        }
                    }
                }
                send = toSend;
                if (!send.isEmpty()) {
                    GraphWriter store = writer.get();
                    if (store == null) {
                        throw new IllegalStateException("the graph store has no writer to relay to.");
                    }
                    try {
                        store.apply(changes, new GraphPosition(upTo), lease.fencingToken());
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

    /** The store's own position, or 0 when it cannot say (then nothing is cut). */
    private long storeAt() {
        GraphPosition p = storePosition.get();
        return p == null ? 0 : p.value();
    }

    /** The position of an outbox row the relay cannot decode and is held before, or null. */
    public synchronized Long unreadablePosition() {
        return unreadablePosition;
    }

    private void clearGap() {
        cursor.reset();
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

    private record Row(long position, String changeId, String kind, String graphIri, byte[] body) {
    }
}
