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
