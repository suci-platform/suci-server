// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.cluster.ClusterException;
import com.ash.suci.core.cluster.Lease;
import com.ash.suci.persistence.OutboxCursor;
import com.ash.suci.persistence.PgCluster;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Matches new Editions against the live rules (S13 §2), under the {@code shelf-matcher} lease, so one node does it at a time. It follows
 * {@code publication_log} through {@link OutboxCursor}, below the shared horizon, so it may lag but never skips a row.
 *
 * <ul>
 * <li>PUBLISHED and RELEASED: the card is evaluated against every ACTIVE and PENDING version whose {@code under} roots cover its Volume
 * (routed by {@code shelf_rule_roots}' GiST index, so rules × Editions is never scanned).</li>
 * <li>SHREDDED: the card's matches are deleted, after any backfill batch already running (ShelfMatches#fenceShreds).</li>
 * <li>ONTOLOGY_PUBLISHED: rules whose expansion changed get a new PENDING version ({@link ShelfRecompiler}); one that cannot be recompiled
 * then is queued as {@code shelf.recompile} and tried again ({@link #retryRecompiles}).</li>
 * <li>A node move (the {@code shelf.rematch} row the move writes in its own transaction): the Editions under the node are matched again, since
 * a rule's {@code under} reads where a document is; until then a document moved in is missing from a dynamic Shelf, and one moved out can still
 * show on it, only to readers who may read it anyway (docs/LIMITS.md).</li>
 * <li>Everything else (SUPERSEDED, QUARANTINED, windows, holds) needs nothing: {@code reader_edition} decides at read time.</li>
 * </ul>
 *
 * <p>It is not a Dock step: ingest never waits on it. A new Edition can therefore be readable before it shows on a dynamic Shelf; that is a
 * lag, never a leak (docs/LIMITS.md). It never calls {@code reader_edition}: a match depends on the Edition's own content alone.
 *
 * <p>Its position, the gap it waits out and the lease token that last moved it are the payload of the one {@code shelf.match} row in
 * {@code work_queue}, changed in the same fenced transaction as the matches it writes; a token older than the recorded one is refused.
 */
public final class ShelfMatcher {

    /** The kind of the one work_queue row that holds the matcher's position (never claimed: it is state, not work). */
    public static final String STATE_KIND = "shelf.match";
    /** The work_queue rows a node move leaves for the matcher (written by {@code PgStacks.move}; never claimed). */
    public static final String REMATCH_KIND = "shelf.rematch";
    /** Log rows read in one transaction, and transactions in one run. */
    static final int LIMIT = 500, MOST_STEPS = 20;
    private static final int CACHE = 4_096;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final System.Logger LOG = System.getLogger(ShelfMatcher.class.getName());

    /** What one run did; {@code holder} false when another node holds the lease. */
    public record Run(boolean holder, int rows, long position) {
    }

    private record Row(String kind, UUID card) {
    }

    private record State(long workId, long position, OutboxCursor.Pending pending, long token) {
    }

    private final DataSource ds;
    private final Cluster cluster;
    private final TypeExpander types;
    private final String node;
    private final Duration ttl;
    private final OutboxCursor<Row> cursor = new OutboxCursor<>("publication_log", "kind, card_id",
            rs -> new Row(rs.getString(2), rs.getObject(3, UUID.class)));
    /** Compiled rules by version: a version never changes. Touched only inside {@link #runOnce()}, which is synchronized. */
    private final Map<String, RuleSql.Compiled> compiled = new LinkedHashMap<>(256, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, RuleSql.Compiled> e) {
            return size() > CACHE;
        }
    };

    public ShelfMatcher(DataSource ds, Cluster cluster, TypeExpander types, String node, Duration ttl) {
        this.ds = ds;
        this.cluster = cluster;
        this.types = types;
        this.node = node;
        this.ttl = ttl;
    }

    /** Takes or extends the lease and matches what has settled since the last run, a batch a transaction. */
    public synchronized Run runOnce() {
        Optional<Lease> lease;
        try {
            lease = cluster.acquire(ShelfVocabulary.MATCHER_LEASE, node, ttl);
        } catch (ClusterException e) {
            return new Run(false, 0, 0);
        }
        if (lease.isEmpty()) {
            return new Run(false, 0, 0);
        }
        int rows = 0;
        long position = 0;
        try {
            for (int i = 0; i < MOST_STEPS; i++) {
                long[] r = step(lease.get());
                rows += (int) r[0];
                position = r[1];
                if (r[0] < LIMIT) {
                    break;
                }
            }
        } catch (ClusterException e) {
            return new Run(false, rows, position);
        } catch (SQLException e) {
            throw new IllegalStateException("the shelf matcher could not run: " + e.getMessage(), e);
        }
        return new Run(true, rows, position);
    }

    /**
     * Tries again the recompiles that failed when their ontology Edition was matched ({@code shelf.recompile} work), at most {@code most},
     * each in a transaction of its own; how many it ran. Any node may run them: each row is held by the transaction that runs it. Needs no
     * lease and touches no field, so it is safe beside {@link #runOnce()}.
     */
    public int retryRecompiles(int most) {
        int done = 0;
        for (int i = 0; i < most; i++) {
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                try {
                    boolean ran = ShelfRecompiler.retryOne(c, types, node);
                    c.commit();
                    if (!ran) {
                        break;
                    }
                    done++;
                } catch (SQLException | RuntimeException e) {
                    c.rollback();
                    throw e;
                } finally {
                    c.setAutoCommit(true);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("the shelf recompiles could not be tried again: " + e.getMessage(), e);
            }
        }
        return done;
    }

    /** Gives the lease up (a clean stop), so the next node need not wait for it to run out. */
    public void stop() {
        try {
            cluster.acquire(ShelfVocabulary.MATCHER_LEASE, node, ttl).ifPresent(cluster::release);
        } catch (RuntimeException ignored) {
            // stopping: the lease runs out by itself
        }
    }

    /** One batch: {rows passed, position after}. */
    private long[] step(Lease lease) throws SQLException {
        State from;
        OutboxCursor.Step<Row> step;
        // the log is read in autocommit, so a gap's barrier is taken at once
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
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
                    throw new ClusterException("fenced: the shelf matcher was moved with token " + now.token() + ", newer than " + lease.fencingToken());
                }
                if ((now == null && from.workId() != 0) || (now != null && now.position() != from.position())) {
                    c.rollback();   // moved under us: read again next time
                    return new long[] {0, now == null ? 0 : now.position()};
                }
                apply(c, step.rows());
                rematchMoved(c);
                long position = step.rows().isEmpty() ? from.position() : step.rows().getLast().position();
                save(c, now, position, step.pending(), lease.fencingToken());
                c.commit();
                return new long[] {step.rows().size(), position};
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    private void apply(Connection c, List<OutboxCursor.Entry<Row>> rows) throws SQLException {
        Set<UUID> fresh = new LinkedHashSet<>(), shredded = new LinkedHashSet<>();
        boolean ontology = false;
        for (OutboxCursor.Entry<Row> e : rows) {
            switch (e.row().kind()) {
                case "PUBLISHED", "RELEASED" -> fresh.add(e.row().card());
                case "SHREDDED" -> shredded.add(e.row().card());
                case "ONTOLOGY_PUBLISHED" -> ontology = true;
                default -> {
                    // reader_edition decides at read time
                }
            }
        }
        if (ontology) {
            // before the matches, so this batch's Editions are also evaluated against the versions it proposes
            ShelfRecompiler.recompileAll(c, types, node);
        }
        if (!fresh.isEmpty()) {
            match(c, fresh.toArray(UUID[]::new));
        }
        if (!shredded.isEmpty()) {
            ShelfMatches.fenceShreds(c, true);
            for (UUID card : shredded) {
                ShelfMatches.forget(c, card);
            }
        }
    }

    /** Evaluates the cards against the live versions whose roots cover them: one statement per version, over its own cards only. */
    private void match(Connection c, UUID[] cards) throws SQLException {
        record Version(UUID shelf, int version, String rule, List<String> pinned) {
        }
        Map<Version, List<UUID>> work = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT r.shelf_id, r.version, sv.rule::text, sv.compiled_for, cc.card_id FROM catalog_cards cc "
                + "JOIN library_nodes n ON n.node_id = cc.volume_node_id JOIN shelf_rule_roots r ON r.root_path @> n.ltree_path "
                + "JOIN shelf_versions sv ON sv.shelf_id = r.shelf_id AND sv.version = r.version AND sv.tx_to IS NULL AND sv.state IN ('ACTIVE', 'PENDING') "
                + "AND sv.rule IS NOT NULL WHERE cc.card_id = ANY (?::uuid[]) ORDER BY 1, 2")) {
            ps.setArray(1, c.createArrayOf("uuid", cards));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Version v = new Version(rs.getObject(1, UUID.class), rs.getInt(2), rs.getString(3), ShelfBackfill.pinned(rs.getArray(4)));
                    work.computeIfAbsent(v, k -> new ArrayList<>()).add(rs.getObject(5, UUID.class));
                }
            }
        }
        for (Map.Entry<Version, List<UUID>> e : work.entrySet()) {
            Version v = e.getKey();
            RuleSql.Compiled k = compiled.get(v.shelf() + "@" + v.version());
            if (k == null) {
                try {
                    k = RuleSql.compile(ShelfRule.parse(v.rule()), types, v.pinned());
                } catch (RuntimeException bad) {
                    // a missed match only hides an Edition from a Shelf, and one rule must not stop every other
                    LOG.log(System.Logger.Level.ERROR, "ALERT shelves: the rule of shelf {0} version {1} cannot be compiled, so new Editions are not matched against it: {2}",
                            v.shelf(), v.version(), bad.getMessage());
                    continue;
                }
                compiled.put(v.shelf() + "@" + v.version(), k);
            }
            ShelfMatches.recordCards(c, v.shelf(), v.version(), k, e.getValue().toArray(UUID[]::new));
        }
    }

    /** Matches again the Editions under each node moved since the last run, against every version with a rule, in the batch's transaction. */
    private void rematchMoved(Connection c) throws SQLException {
        List<UUID> nodes = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = 'DONE', finished_at = now() WHERE kind = ? AND state = 'READY' "
                + "RETURNING payload ->> 'nodeId'")) {
            ps.setString(1, REMATCH_KIND);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    nodes.add(UUID.fromString(rs.getString(1)));
                }
            }
        }
        if (nodes.isEmpty()) {
            return;
        }
        // after any backfill batch still running on the old places
        ShelfMatches.fenceShreds(c, true);
        List<UUID> cards = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT cc.card_id FROM library_nodes m JOIN library_nodes v ON v.ltree_path <@ m.ltree_path "
                + "JOIN catalog_cards cc ON cc.volume_node_id = v.node_id WHERE m.node_id = ANY (?::uuid[])")) {
            ps.setArray(1, c.createArrayOf("uuid", nodes.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cards.add(rs.getObject(1, UUID.class));
                }
            }
        }
        if (cards.isEmpty()) {
            return;
        }
        UUID[] moved = cards.toArray(UUID[]::new);
        record Version(UUID shelf, int version, String rule, List<String> pinned) {
        }
        List<Version> versions = new ArrayList<>();
        // only versions whose roots touch a moved node, or that hold a match of a moved Edition (moved out)
        // each version's newest row first, then the filter: a version abandoned after an earlier PENDING row is not matched again
        try (PreparedStatement ps = c.prepareStatement("SELECT sv.shelf_id, sv.version, sv.rule::text, sv.compiled_for FROM (SELECT DISTINCT ON (shelf_id, version) * "
                + "FROM shelf_versions WHERE rule IS NOT NULL ORDER BY shelf_id, version, tx_from DESC) sv WHERE sv.state <> 'ABANDONED' AND (EXISTS (SELECT 1 FROM shelf_rule_roots r "
                + "JOIN library_nodes m ON r.root_path @> m.ltree_path OR r.root_path <@ m.ltree_path WHERE r.shelf_id = sv.shelf_id AND r.version = sv.version "
                + "AND m.node_id = ANY (?::uuid[])) OR EXISTS (SELECT 1 FROM shelf_matches x WHERE x.shelf_id = sv.shelf_id AND x.version = sv.version "
                + "AND x.card_id = ANY (?::uuid[]))) ORDER BY sv.shelf_id, sv.version")) {
            ps.setArray(1, c.createArrayOf("uuid", nodes.toArray()));
            ps.setArray(2, c.createArrayOf("uuid", moved));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    versions.add(new Version(rs.getObject(1, UUID.class), rs.getInt(2), rs.getString(3), ShelfBackfill.pinned(rs.getArray(4))));
                }
            }
        }
        for (Version v : versions) {
            RuleSql.Compiled k;
            try {
                k = RuleSql.compile(ShelfRule.parse(v.rule()), types, v.pinned());
            } catch (RuntimeException bad) {
                LOG.log(System.Logger.Level.ERROR, "ALERT shelves: the rule of shelf {0} version {1} cannot be compiled, so a moved node is not matched against it: {2}",
                        v.shelf(), v.version(), bad.getMessage());
                continue;
            }
            ShelfMatches.forget(c, v.shelf(), v.version(), moved);
            ShelfMatches.recordCards(c, v.shelf(), v.version(), k, moved);
        }
    }

    /** Where a matcher with no recorded position starts: the log's first row, so nothing logged before its first run is missed. */
    private static long start(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(min(position) - 1, 0) FROM publication_log"); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static Optional<State> state(Connection c, boolean lock) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT work_id, payload::text FROM work_queue WHERE kind = ? ORDER BY work_id LIMIT 1" + (lock ? " FOR UPDATE" : ""))) {
            ps.setString(1, STATE_KIND);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                JsonNode p = JSON.readTree(rs.getString(2));
                JsonNode g = p.path("pending");
                OutboxCursor.Pending pending = g.isObject()
                        ? new OutboxCursor.Pending(g.path("position").asLong(), g.path("seenBy").asLong(), g.hasNonNull("barrier") ? g.path("barrier").asLong() : null)
                        : null;
                return Optional.of(new State(rs.getLong(1), p.path("position").asLong(), pending, p.path("token").asLong()));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("the shelf matcher's position cannot be read", e);
            }
        }
    }

    private static void save(Connection c, State now, long position, OutboxCursor.Pending pending, long token) throws SQLException {
        ObjectNode p = JSON.createObjectNode().put("position", position).put("token", token);
        if (pending != null) {
            ObjectNode g = p.putObject("pending").put("position", pending.position()).put("seenBy", pending.seenBy());
            if (pending.barrier() != null) {
                g.put("barrier", pending.barrier().longValue());
            }
        }
        if (now == null) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload, state) VALUES (?, ?, ?::jsonb, 'READY')")) {
                ps.setString(1, STATE_KIND);
                ps.setString(2, STATE_KIND);
                ps.setString(3, p.toString());
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET payload = ?::jsonb WHERE work_id = ?")) {
                ps.setString(1, p.toString());
                ps.setLong(2, now.workId());
                ps.executeUpdate();
            }
        }
    }
}
