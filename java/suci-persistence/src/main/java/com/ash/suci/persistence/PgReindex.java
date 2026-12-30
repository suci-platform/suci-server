// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Which Editions are indexed again (Sprint 11), as {@code reindex} jobs in the work queue, one for each Edition. Only published ones, where search
 * is on, that have an active key or, without a key, are what a reader sees now; never a shredded one. The job decides again when it runs.
 */
public final class PgReindex {

    public static final String REINDEX = "reindex";
    private static final String EMBED = "embed";

    private static final String EDITIONS = "FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id "
            + "LEFT JOIN edition_keys ek ON ek.key_id = cc.key_id LEFT JOIN chunk_state s ON s.card_id = cc.card_id ";
    private static final String ELIGIBLE = "NOT search_is_off(cc.volume_node_id) "
            + "AND EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = cc.card_id AND e.kind IN ('PUBLISHED','RELEASED')) "
            + "AND NOT EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = cc.card_id AND e.kind = 'SHREDDED') "
            + "AND (ek.state = 'ACTIVE' OR (cc.key_id IS NULL AND cc.card_id = " + ReaderSql.editionNow("cc.volume_node_id") + ")) ";
    private static final String PAYLOAD = "jsonb_build_object('card', card_id, 'kind', kind)";

    private PgReindex() {
    }

    /** Queues every Edition at or under a node. Newer Editions are queued last, because the newest work is taken first. */
    static int under(Connection c, CallNumber node) throws SQLException {
        return queue(c, "n.ltree_path <@ ?::ltree", "{}", node.ltree());
    }

    /** As {@link #under}, asked for by {@code who}, which the work records; an Edition with such work still waiting gets no more. */
    public static int request(Connection c, CallNumber node, String who, String reason) throws SQLException {
        return queue(c, "n.ltree_path <@ ?::ltree AND NOT EXISTS (SELECT 1 FROM work_queue q WHERE q.partition_key = cc.card_id::text "
                + "AND q.kind = 'reindex' AND q.state = 'READY')", PgDock.json("by", who, "reason", reason), node.ltree());
    }

    /** After a move: the Editions with no passages because search was off where they were, or all when their Volume has another name now. */
    static int moved(Connection c, UUID node, boolean renamed) throws SQLException {
        return queue(c, "n.ltree_path <@ (SELECT ltree_path FROM library_nodes WHERE node_id = ?)" + (renamed ? "" : " AND s.card_id IS NULL"), "{}", node);
    }

    private static int queue(Connection c, String which, String more, Object at) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload) SELECT kind, card_id::text, ?::jsonb || " + PAYLOAD
                + " FROM (SELECT '" + REINDEX + "'::text AS kind, cc.card_id " + EDITIONS + "WHERE " + which + " AND " + ELIGIBLE + "ORDER BY cc.card_no) x")) {
            ps.setString(1, more);
            ps.setObject(2, at);
            return ps.executeUpdate();
        }
    }

    /**
     * Queues published Editions never indexed or indexed by another version, and, if {@code vectors}, those whose passages lack vectors, up to
     * {@code most} pieces of such work open at once. An Edition whose last try failed waits an hour. One node sweeps at a time; while nodes of two
     * releases run, versions are not compared, or each would undo the other's work. Returns how many it queued.
     */
    public static int sweep(DataSource ds, String version, boolean vectors, int most) throws SQLException {
        return sweep(ds, version, vectors, most, 0);
    }

    /**
     * {@link #sweep(DataSource, String, boolean, int)} for an embedder in use of residency rank {@code rank} (S15, review B2): an Edition that rule 1
     * or its policy keeps from that embedder is not queued for vectors, so it is not closed unsent and queued again every sweep.
     */
    public static int sweep(DataSource ds, String version, boolean vectors, int most, int rank) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                int queued = 0;
                if (number(c, "SELECT pg_try_advisory_xact_lock(hashtextextended('suci-reindex-sweep', 0))::int") == 1) {
                    int room = most - number(c, "SELECT count(*) FROM (SELECT 1 FROM work_queue WHERE kind IN ('reindex','embed') "
                            + "AND state IN ('READY','CLAIMED') LIMIT " + most + ") x");
                    if (room > 0) {
                        queued = due(c, REINDEX, "(s.card_id IS NULL OR (s.version <> ? AND (SELECT count(DISTINCT m.version) FROM cluster_members m "
                                + "WHERE m.heartbeat_at > now() - interval '1 minute') <= 1))", room, version);
                    }
                    if (vectors && room > queued) {
                        queued += due(c, EMBED, "s.passages > 0 AND s.vectors_of IS DISTINCT FROM (SELECT embed_model_used())"
                                + PgEmbedPolicies.allowed(rank), room - queued);
                    }
                }
                c.commit();
                return queued;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    /** The failed tries of an Edition queued again are deleted, so one that always fails does not fill the queue. */
    private static int due(Connection c, String kind, String which, int most, String... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("WITH due AS MATERIALIZED (SELECT '" + kind + "'::text AS kind, cc.card_id, cc.card_no " + EDITIONS + "WHERE "
                + which + " AND NOT EXISTS (SELECT 1 FROM work_queue q WHERE q.partition_key = cc.card_id::text AND q.kind IN ('reindex','embed') "
                + "AND (q.state IN ('READY','CLAIMED') OR (q.kind = '" + kind + "' AND q.state = 'FAILED' AND q.finished_at > now() - interval '1 hour'))) AND "
                + ELIGIBLE + "ORDER BY cc.card_no DESC LIMIT ?), "
                + "gone AS (DELETE FROM work_queue q USING due WHERE q.partition_key = due.card_id::text AND q.kind = due.kind AND q.state = 'FAILED') "
                + "INSERT INTO work_queue (kind, partition_key, payload) SELECT kind, card_id::text, " + PAYLOAD + " FROM (SELECT * FROM due ORDER BY card_no) x")) {
            int i = 1;
            for (String a : args) {
                ps.setString(i++, a);
            }
            ps.setInt(i, most);
            return ps.executeUpdate();
        }
    }

    /** Queues the {@code embed} job of an Edition indexed again, if a passage of it has no vector and no such job waits to start. */
    public static void vectors(Connection c, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM chunk_state s WHERE s.card_id = ? AND s.passages > 0 AND s.vectors_of IS DISTINCT FROM "
                + "(SELECT embed_model_used()) AND NOT EXISTS (SELECT 1 FROM work_queue q WHERE q.partition_key = ? AND q.kind = 'embed' AND q.state = 'READY')")) {
            ps.setObject(1, card);
            ps.setString(2, card.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return;
                }
            }
        }
        PgDock.enqueueJob(c, EMBED, card);
    }

    private static int number(Connection c, String sql) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
