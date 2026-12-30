// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/** Audit lines of the ripple: ALLOWED, DENIED or FAILED, with ids and counts in the detail and never text, a value or a withheld count. */
final class RippleAudit {

    /** Who a run's lines are written as. */
    static final String SYSTEM = "system";

    private RippleAudit() {
    }

    static void line(Connection c, String node, String principal, String action, String target, String outcome, String detailJson) throws SQLException {
        if (!outcome.equals("ALLOWED") && !outcome.equals("DENIED") && !outcome.equals("FAILED")) {
            throw new IllegalArgumentException("An audit outcome is ALLOWED, DENIED or FAILED.");
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, action, target, outcome, detail, node_id) VALUES (?, ?, ?, ?, ?::jsonb, ?)")) {
            ps.setString(1, principal);
            ps.setString(2, action);
            ps.setString(3, target);
            ps.setString(4, outcome);
            ps.setString(5, detailJson);
            ps.setString(6, node);
            ps.executeUpdate();
        }
    }
}
