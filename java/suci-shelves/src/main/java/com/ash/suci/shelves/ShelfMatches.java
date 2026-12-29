// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Writes {@code shelf_matches} and {@code shelf_volume_index} together, in the caller's transaction: the backfill and the matcher (S13 §2)
 * record a match here and nowhere else, so the index the member read starts from never disagrees with the matches. Ids only; idempotent.
 */
public final class ShelfMatches {

    private ShelfMatches() {
    }

    /** Records that the card matches the version's rule (and that its Volume has a match). Running it twice has the effect of once. */
    public static void record(Connection c, UUID shelf, int version, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_matches (shelf_id, version, card_id, volume_node_id) "
                + "SELECT ?, ?, card_id, volume_node_id FROM catalog_cards WHERE card_id = ? ON CONFLICT DO NOTHING")) {
            ps.setObject(1, shelf);
            ps.setInt(2, version);
            ps.setObject(3, card);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_volume_index (shelf_id, version, path_ord, volume_node_id) "
                + "SELECT ?, ?, n.ltree_path, n.node_id FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE cc.card_id = ? "
                + "ON CONFLICT DO NOTHING")) {
            ps.setObject(1, shelf);
            ps.setInt(2, version);
            ps.setObject(3, card);
            ps.executeUpdate();
        }
    }

    /** The lock a backfill batch holds shared and a shred's forget holds alone (see {@link #fenceShreds}). */
    private static final String SHRED_FENCE = "SELECT pg_advisory_xact_lock%s(hashtext('suci.shelf-shred'))";

    /** Not shredded: a backfill or the matcher never records a match for a shredded Edition. */
    private static final String NOT_SHREDDED = " AND NOT EXISTS (SELECT 1 FROM edition_events se WHERE se.card_id = cc.card_id AND se.kind = 'SHREDDED')";

    /**
     * Records the matches of the cards numbered in {@code (after, upTo]} (every committed card, readable or not, so as-of reads and later
     * releases are right), with their Volumes' index rows. Called by the backfill, under {@link #fenceShreds}{@code (c, false)}.
     */
    static void recordRange(Connection c, UUID shelf, int version, RuleSql.Compiled rule, long after, long upTo) throws SQLException {
        recordWhere(c, shelf, version, rule, "cc.card_no > ? AND cc.card_no <= ?", ps -> {
            ps.setLong(3, after);
            ps.setLong(4, upTo);
            return 5;
        });
    }

    /** Records the matches among {@code cards} (the matcher: a batch of newly published or released Editions). */
    static void recordCards(Connection c, UUID shelf, int version, RuleSql.Compiled rule, UUID[] cards) throws SQLException {
        recordWhere(c, shelf, version, rule, "cc.card_id = ANY (?::uuid[])", ps -> {
            ps.setArray(3, c.createArrayOf("uuid", cards));
            return 4;
        });
    }

    @FunctionalInterface
    private interface Filter {
        /** Binds the filter's parameters from position 3; returns the next free one. */
        int bind(PreparedStatement ps) throws SQLException;
    }

    private static void recordWhere(Connection c, UUID shelf, int version, RuleSql.Compiled rule, String filter, Filter bind) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("WITH m AS (INSERT INTO shelf_matches (shelf_id, version, card_id, volume_node_id) "
                + "SELECT ?, ?, cc.card_id, cc.volume_node_id FROM catalog_cards cc WHERE " + filter + NOT_SHREDDED + " AND " + rule.sql("cc")
                + " ON CONFLICT DO NOTHING RETURNING volume_node_id) "
                + "INSERT INTO shelf_volume_index (shelf_id, version, path_ord, volume_node_id) SELECT DISTINCT ?::uuid, ?::int, n.ltree_path, n.node_id "
                + "FROM m JOIN library_nodes n ON n.node_id = m.volume_node_id ON CONFLICT DO NOTHING")) {
            ps.setObject(1, shelf);
            ps.setInt(2, version);
            int next = rule.bind(ps, bind.bind(ps));
            ps.setObject(next, shelf);
            ps.setInt(next + 1, version);
            ps.executeUpdate();
        }
    }

    /**
     * Orders a shred's forget after every backfill batch already running: a batch takes this lock shared ({@code alone} false), a forget
     * alone. Without it a batch whose snapshot predates the shred could commit its match after the forget had run, and keep it for ever; with
     * it, a batch that starts after the forget sees the shred and records nothing.
     */
    static void fenceShreds(Connection c, boolean alone) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(SHRED_FENCE.formatted(alone ? "" : "_shared"))) {
            ps.executeQuery().close();
        }
    }

    /** One version's matches of {@code cards}, and the index rows of Volumes left with none (a move: the cards are matched again after). */
    static void forget(Connection c, UUID shelf, int version, UUID[] cards) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("WITH gone AS (DELETE FROM shelf_matches WHERE shelf_id = ? AND version = ? AND card_id = ANY (?::uuid[]) "
                + "RETURNING volume_node_id) DELETE FROM shelf_volume_index v USING (SELECT DISTINCT volume_node_id FROM gone) g WHERE v.shelf_id = ? "
                + "AND v.version = ? AND v.volume_node_id = g.volume_node_id AND NOT EXISTS (SELECT 1 FROM shelf_matches m WHERE m.shelf_id = v.shelf_id "
                + "AND m.version = v.version AND m.volume_node_id = v.volume_node_id AND m.card_id <> ALL (?::uuid[]))")) {
            ps.setObject(1, shelf);
            ps.setInt(2, version);
            ps.setArray(3, c.createArrayOf("uuid", cards));
            ps.setObject(4, shelf);
            ps.setInt(5, version);
            ps.setArray(6, c.createArrayOf("uuid", cards));
            ps.executeUpdate();
        }
    }

    /**
     * A shred: deletes every match of the card, and the index rows of Volumes left with no match. A kept match would answer "was it on this
     * shelf?" about shredded content.
     */
    public static void forget(Connection c, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("WITH gone AS (DELETE FROM shelf_matches WHERE card_id = ? RETURNING shelf_id, version, volume_node_id) "
                + "DELETE FROM shelf_volume_index v USING (SELECT DISTINCT shelf_id, version, volume_node_id FROM gone) g WHERE v.shelf_id = g.shelf_id "
                + "AND v.version = g.version AND v.volume_node_id = g.volume_node_id AND NOT EXISTS (SELECT 1 FROM shelf_matches m WHERE m.shelf_id = g.shelf_id "
                + "AND m.version = g.version AND m.volume_node_id = g.volume_node_id AND m.card_id <> ?)")) {
            ps.setObject(1, card);
            ps.setObject(2, card);
            ps.executeUpdate();
        }
    }
}
