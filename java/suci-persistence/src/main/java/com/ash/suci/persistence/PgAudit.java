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
 * set, so compliance officers and auditors see every such read on its own list; one that reached it only through a break-glass grant carries
 * the grant's id (S17 §2), which is how its review lists what was read.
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
        try (Connection c = ds.getConnection()) {
            String mark = CONTENT_READ.equals(action) && "ALLOWED".equals(outcome) && target != null ? breakGlass(c, principal, target) : null;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO audit_log (principal_id, action, target, outcome, privileged, node_id, detail) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)")) {
                bind(ps, principal, action, target, outcome, privileged, nodeId, mark);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the audit log refused a line: " + e.getMessage(), e);
        }
    }

    /** The action of a read of an Edition's content (its text, tables or extracts): the line a break-glass read is marked on. */
    public static final String CONTENT_READ = "content.read";

    /**
     * S17 §2: a content read made under a live break-glass grant carries the grant's id (and the Volume's Call Number, for its review) beside
     * the ordinary line, as {@code {"breakGlass":…,"callNumber":…}}. A read the person could have made without the grant is not marked. The
     * target is the Edition's DN, alone or followed by " tables" or " extracts". Null when there is nothing to mark.
     */
    static String breakGlass(Connection c, String principal, String target) throws SQLException {
        String grant, callNumber, path;
        java.util.List<String> types;
        try (PreparedStatement ps = c.prepareStatement("SELECT b.grant_id::text, n.call_number, n.ltree_path::text, n.rdn_types FROM catalog_cards cc "
                + "JOIN library_nodes n ON n.node_id = cc.volume_node_id JOIN break_glass_paths(?, now(), now()) b ON b.ltree_path @> n.ltree_path "
                + "WHERE cc.edition_dn = ? OR cc.edition_dn = regexp_replace(?, ' (tables|extracts)$', '') ORDER BY nlevel(b.ltree_path) DESC, b.grant_id LIMIT 1")) {
            bind(ps, principal, target, target);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                grant = rs.getString(1);
                callNumber = rs.getString(2);
                path = rs.getString(3);
                types = java.util.Arrays.asList((String[]) rs.getArray(4).getArray());
            }
        }
        if (PgAccessControl.readsWithoutBreakGlass(c, principal, com.ash.suci.core.CallNumber.fromLtree(path, types))) {
            return null;
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT jsonb_build_object('breakGlass', ?::text, 'callNumber', ?::text)::text")) {
            bind(ps, grant, callNumber);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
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
