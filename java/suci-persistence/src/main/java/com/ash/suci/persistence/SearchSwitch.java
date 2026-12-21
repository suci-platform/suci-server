// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

/**
 * Where search is turned off ({@code search_off}, Sprint 11): at a node and everything under it, with no exception lower down. Turning it off
 * deletes the passages there in the same transaction (the table's trigger); nothing there is indexed while it is off.
 */
public final class SearchSwitch {

    private SearchSwitch() {
    }

    /** The highest node at or above {@code node} where search is turned off; empty when it is on. */
    public static Optional<CallNumber> offAt(Connection c, CallNumber node) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT o.call_number FROM search_off s JOIN library_nodes o USING (node_id) "
                + "WHERE o.ltree_path @> ?::ltree ORDER BY nlevel(o.ltree_path) LIMIT 1")) {
            ps.setString(1, node.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(CallNumber.parse(rs.getString(1))) : Optional.empty();
            }
        }
    }

    /** Turns search off at a node; doing it twice changes nothing. */
    public static void off(Connection c, CallNumber node, String who, String reason) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO search_off (node_id, set_by, reason) SELECT node_id, ?, ? FROM library_nodes "
                + "WHERE call_number = ? ON CONFLICT (node_id) DO NOTHING")) {
            ps.setString(1, who);
            ps.setString(2, reason);
            ps.setString(3, node.toString());
            ps.executeUpdate();
        }
    }

    /** Turns search on again at the node where it was turned off, and queues its Editions to be indexed again. */
    public static void on(Connection c, CallNumber node) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM search_off WHERE node_id = (SELECT node_id FROM library_nodes WHERE call_number = ?)")) {
            ps.setString(1, node.toString());
            if (ps.executeUpdate() == 0) {
                throw new IllegalStateException("Search is not turned off at " + node + ".");
            }
        }
        PgReindex.under(c, node);
    }
}
