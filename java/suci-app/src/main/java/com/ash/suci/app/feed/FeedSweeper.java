// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import com.ash.suci.app.feed.FeedSubscriptions.Settled;
import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.cluster.ClusterException;
import com.ash.suci.core.cluster.Lease;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.persistence.PgCluster;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The feed's sweeper (the {@code feed.sweep} job), under the {@code feed-sweep} lease, so one node does it at a time:
 *
 * <ul>
 * <li><b>Window boundaries.</b> No transaction writes anything when an effective time or an expiry passes, so the sweeper logs
 * {@code WINDOW_OPENED} and {@code WINDOW_CLOSED} with the event's time set to the boundary, not the sweep. It never logs one boundary twice.</li>
 * <li><b>The settled head</b>, where new subscriptions start, walked on from where it last was.</li>
 * <li><b>Retention</b>: rows older than {@code suci.feed.retention-days} go through {@code publication_log_prune}, a prefix at a time.</li>
 * </ul>
 *
 * Its progress (the last boundary time swept, the settled head and the gap above it) is the payload of the one {@code feed.sweep} row in
 * {@code work_queue}, changed in the same fenced transaction as the rows it logs.
 */
@Component
public class FeedSweeper {

    static final String LEASE = "feed-sweep";
    /** Boundaries logged in one transaction; more wait for the next sweep. */
    static final int MOST_BOUNDARIES = 2_000;
    /** Rows pruned in one transaction, and transactions in one sweep. */
    static final int PRUNE_BATCH = 10_000, PRUNE_ROUNDS = 20;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(FeedSweeper.class);

    /** What one sweep did; {@code holder} false when another node holds the lease. */
    record Run(boolean holder, int boundaries, int pruned, long settled) {
    }

    private final DataSource ds;
    private final Cluster cluster;
    private final FeedSettings settings;
    private final String nodeId;

    public FeedSweeper(DataSource ds, Cluster cluster, FeedSettings settings, SuciConfig config) {
        this.ds = ds;
        this.cluster = cluster;
        this.settings = settings;
        this.nodeId = config.node().id();
    }

    @Scheduled(initialDelayString = "${suci.feed.sweep-seconds:5}000", fixedDelayString = "${suci.feed.sweep-seconds:5}000")
    public void scheduled() {
        try {
            sweep();
        } catch (RuntimeException e) {
            LOG.warn("Feed: the sweep failed and will run again: {}", e.getMessage());
        }
    }

    /** One sweep, if this node holds (or takes) the lease. */
    Run sweep() {
        Optional<Lease> lease;
        try {
            lease = cluster.acquire(LEASE, nodeId, Duration.ofSeconds(60));
        } catch (ClusterException e) {
            return new Run(false, 0, 0, 0);
        }
        if (lease.isEmpty()) {
            return new Run(false, 0, 0, 0);
        }
        try {
            Settled settled;
            // the head is walked in autocommit, so a gap's barrier is taken at once
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                Settled from = FeedSubscriptions.recorded(c).orElse(null);
                if (from == null) {
                    try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(min(position) - 1, 0) FROM publication_log"); ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        from = new Settled(rs.getLong(1), null);
                    }
                }
                settled = FeedSubscriptions.walk(c, from, settings.window());
            }
            int boundaries = windows(lease.get(), settled);
            int pruned = prune();
            return new Run(true, boundaries, pruned, settled.position());
        } catch (SQLException e) {
            throw new IllegalStateException("the feed sweep failed: " + e.getMessage(), e);
        } catch (ClusterException e) {
            LOG.info("Feed: {}", e.getMessage());
            return new Run(false, 0, 0, 0);
        }
    }

    /** Logs the boundaries passed since the last sweep and records the progress, in one transaction fenced by the lease. */
    private int windows(Lease lease, Settled settled) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                PgCluster.fence(c, lease);
                Long work = null;
                Instant through = null;
                try (PreparedStatement ps = c.prepareStatement("SELECT work_id, payload FROM work_queue WHERE kind = ? AND state = 'READY' "
                        + "ORDER BY work_id LIMIT 1 FOR UPDATE")) {
                    ps.setString(1, FeedSubscriptions.SWEEP);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            work = rs.getLong(1);
                            JsonNode p = JSON.readTree(rs.getString(2));
                            through = p.hasNonNull("through") ? Instant.parse(p.path("through").asText()) : null;
                        }
                    } catch (com.fasterxml.jackson.core.JsonProcessingException | java.time.format.DateTimeParseException e) {
                        through = null;
                    }
                }
                Instant now;
                try (PreparedStatement ps = c.prepareStatement("SELECT now()"); ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    now = rs.getTimestamp(1).toInstant();
                }
                // the first sweep starts now: a boundary before the feed existed has no one to tell
                // and each sweep looks back a while past its progress: an Edition or window that committed after its boundary was swept (a
                // transaction that ran long) is still logged; one already logged is not logged again
                Instant done = through == null ? now : through;
                Instant from = through == null ? now : through.minus(settings.sweepLookback());
                int logged = 0;
                Instant upTo = done;
                if (now.isAfter(from)) {
                    Boundaries b = boundaries(c, from, now);
                    logged = b.logged();
                    upTo = b.through().isAfter(done) ? b.through() : done;   // progress never goes back
                }
                ObjectNode payload = JSON.createObjectNode().put("through", upTo.toString()).put("settled", settled.position());
                payload.set("pending", FeedSubscriptions.json(settled.pending()));
                if (work == null) {
                    try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload, state) VALUES (?, ?, ?::jsonb, 'READY')")) {
                        ps.setString(1, FeedSubscriptions.SWEEP);
                        ps.setString(2, FeedSubscriptions.SWEEP);
                        ps.setString(3, payload.toString());
                        ps.executeUpdate();
                    }
                } else {
                    try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET payload = ?::jsonb, attempts = attempts + 1, "
                            + "available_at = now() WHERE work_id = ?")) {
                        ps.setString(1, payload.toString());
                        ps.setLong(2, work);
                        ps.executeUpdate();
                    }
                }
                c.commit();
                return logged;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    private record Boundaries(int logged, Instant through) {
    }

    /**
     * The window boundaries in {@code (from, to]}, the earliest first, at most {@link #MOST_BOUNDARIES} (with every boundary at the same instant as
     * the last): a document's own window as it stands now, and each Edition's. A boundary already logged is not logged again.
     */
    private static Boundaries boundaries(Connection c, Instant from, Instant to) throws SQLException {
        String range = " > ? AND %s <= ?";
        String all = "WITH b0 AS (SELECT w.volume_node_id AS v, w.effective_at AS t, 'WINDOW_OPENED' AS k FROM volume_windows w WHERE w.tx_to IS NULL "
                + "AND w.effective_at IS NOT NULL AND w.effective_at" + range.formatted("w.effective_at")
                + " UNION SELECT w.volume_node_id, w.expires_at, 'WINDOW_CLOSED' FROM volume_windows w WHERE w.tx_to IS NULL "
                + "AND w.expires_at IS NOT NULL AND w.expires_at" + range.formatted("w.expires_at")
                + " UNION SELECT cc.volume_node_id, cc.effective_at, 'WINDOW_OPENED' FROM catalog_cards cc WHERE cc.effective_at IS NOT NULL AND cc.effective_at"
                + range.formatted("cc.effective_at")
                + " UNION SELECT cc.volume_node_id, cc.expires_at, 'WINDOW_CLOSED' FROM catalog_cards cc WHERE cc.expires_at IS NOT NULL AND cc.expires_at"
                + range.formatted("cc.expires_at") + "), "
                // only those not logged yet: the looked-back stretch is mostly logged already, and must not fill a batch
                + "todo AS (SELECT * FROM b0 WHERE NOT EXISTS (SELECT 1 FROM publication_log l WHERE l.volume_node_id = b0.v AND l.kind = b0.k AND l.at = b0.t)), "
                + "b AS (SELECT * FROM todo) ";
        // where this sweep stops: before the first boundary past the batch (or at it, when the whole batch is one instant)
        Instant first = null, next = null;
        try (PreparedStatement ps = c.prepareStatement(all + "SELECT (SELECT min(t) FROM b), (SELECT t FROM b ORDER BY t OFFSET " + MOST_BOUNDARIES + " LIMIT 1)")) {
            bind(ps, from, to);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                first = rs.getTimestamp(1) == null ? null : rs.getTimestamp(1).toInstant();
                next = rs.getTimestamp(2) == null ? null : rs.getTimestamp(2).toInstant();
            }
        }
        if (first == null) {
            return new Boundaries(0, to);
        }
        Instant through = next == null ? to : next.equals(first) ? next : next.minusNanos(1_000);
        int logged = 0;
        try (PreparedStatement ps = c.prepareStatement(all + "SELECT b.v, b.t, b.k FROM b WHERE b.t <= ? ORDER BY b.t, b.v, b.k");
             PreparedStatement insert = c.prepareStatement("INSERT INTO publication_log (kind, volume_node_id, at) VALUES (?, ?, ?)")) {
            bind(ps, from, to);
            ps.setObject(9, java.time.OffsetDateTime.ofInstant(through, java.time.ZoneOffset.UTC));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    insert.setString(1, rs.getString(3));
                    insert.setObject(2, rs.getObject(1));
                    insert.setObject(3, rs.getObject(2, java.time.OffsetDateTime.class));
                    insert.addBatch();
                    logged++;
                }
            }
            if (logged > 0) {
                insert.executeBatch();
            }
        }
        return new Boundaries(logged, through);
    }

    private static void bind(PreparedStatement ps, Instant from, Instant to) throws SQLException {
        for (int i = 0; i < 4; i++) {
            ps.setObject(2 * i + 1, java.time.OffsetDateTime.ofInstant(from, java.time.ZoneOffset.UTC));
            ps.setObject(2 * i + 2, java.time.OffsetDateTime.ofInstant(to, java.time.ZoneOffset.UTC));
        }
    }

    /** Prunes rows older than the retention, a prefix at a time. */
    private int prune() throws SQLException {
        int total = 0;
        long days = settings.retention().toDays();
        for (int round = 0; round < PRUNE_ROUNDS; round++) {
            int n;
            try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT publication_log_prune(make_interval(days => ?), ?)")) {
                ps.setInt(1, (int) days);
                ps.setInt(2, PRUNE_BATCH);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    n = rs.getInt(1);
                }
            }
            total += n;
            if (n < PRUNE_BATCH) {
                break;
            }
        }
        return total;
    }
}
