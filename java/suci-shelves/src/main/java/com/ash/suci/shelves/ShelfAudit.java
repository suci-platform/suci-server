// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * The audit line of the Shelves background work (the backfill, the matcher's recompile, the expiry), written as {@code system}, in the
 * caller's transaction so the line and the change commit together. Never a count or a percentage: an auditor reads that a version switched,
 * not how much it matched.
 */
final class ShelfAudit {

    static final String SYSTEM = "system";

    private ShelfAudit() {
    }

    static void line(Connection c, String node, String action, String target, String outcome) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, action, target, outcome, node_id) VALUES (?, ?, ?, ?, ?)")) {
            ps.setString(1, SYSTEM);
            ps.setString(2, action);
            ps.setString(3, target);
            ps.setString(4, outcome);
            ps.setString(5, node);
            ps.executeUpdate();
        }
    }
}
