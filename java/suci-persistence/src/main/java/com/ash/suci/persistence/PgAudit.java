// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;
import static com.ash.suci.persistence.PgAccessControl.instant;
import static com.ash.suci.persistence.PgAccessControl.ts;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;

/**
 * The audit log (append-only). A content read that reached the content only through system-admin is written with {@code privileged}
 * set, so compliance officers and auditors see every such read on its own list.
 */
public final class PgAudit {

    /** One line of the log. */
    public record Line(long id, Instant at, String principal, String action, String target, String outcome, boolean privileged, String node) {
    }

    private final DataSource ds;
    private final String nodeId;

    public PgAudit(DataSource ds, String nodeId) {
        this.ds = ds;
        this.nodeId = nodeId;
    }

    public void record(String principal, String action, String target, String outcome, boolean privileged) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO audit_log (principal_id, action, target, outcome, privileged, node_id) VALUES (?, ?, ?, ?, ?, ?)")) {
            bind(ps, principal, action, target, outcome, privileged, nodeId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("the audit log refused a line: " + e.getMessage(), e);
        }
    }

    /** Privileged reads since a point, newest first. */
    public List<Line> privileged(Instant since, int limit) {
        return lines(since, true, limit);
    }

    /** The log since a point, newest first; only privileged lines when asked. */
    public List<Line> lines(Instant since, boolean privilegedOnly, int limit) {
        List<Line> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT audit_id, at, principal_id, action, target, outcome, privileged, "
                + "node_id FROM audit_log WHERE (privileged OR NOT ?) AND at >= ? ORDER BY at DESC, audit_id DESC LIMIT ?")) {
            bind(ps, privilegedOnly, ts(since), limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Line(rs.getLong(1), instant(rs, 2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                            rs.getBoolean(7), rs.getString(8)));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the audit log could not be read: " + e.getMessage(), e);
        }
        return out;
    }
}
