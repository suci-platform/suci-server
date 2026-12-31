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
     * target is the Edition's DN, alone or followed by " tables" or " extracts", and by " via MCP" from the MCP door. An agent reads under
     * the grant of a person behind it (its card is met with theirs), so every one of {@code people_behind(principal)} is asked (review B5).
     * Null when there is nothing to mark.
     */
    static String breakGlass(Connection c, String principal, String target) throws SQLException {
        String grant, callNumber, path, person;
        java.util.List<String> types;
        try (PreparedStatement ps = c.prepareStatement("SELECT b.grant_id::text, n.call_number, n.ltree_path::text, n.rdn_types, pb.person FROM catalog_cards cc "
                + "JOIN library_nodes n ON n.node_id = cc.volume_node_id CROSS JOIN people_behind(?) AS pb(person) "
                + "JOIN LATERAL break_glass_paths(pb.person, now(), now()) b ON b.ltree_path @> n.ltree_path "
                + "WHERE cc.edition_dn = ? OR cc.edition_dn = regexp_replace(?, '( (tables|extracts))?( via MCP)?$', '') "
                + "ORDER BY nlevel(b.ltree_path) DESC, b.grant_id LIMIT 1")) {
            bind(ps, principal, target, target);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                grant = rs.getString(1);
                callNumber = rs.getString(2);
                path = rs.getString(3);
                types = java.util.Arrays.asList((String[]) rs.getArray(4).getArray());
                person = rs.getString(5);
            }
        }
        if (PgAccessControl.readsWithoutBreakGlass(c, person, com.ash.suci.core.CallNumber.fromLtree(path, types))) {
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

    /**
     * The live break-glass grant the principal, or a person behind it, holds now (the latest opened); null when none. A search, graph, facts
     * or Librarian line written while one is live carries its id with no Call Number (S17 review ruling 1, L3w), so the review sees that the
     * person searched while the glass was broken.
     */
    public static String liveGrant(Connection c, String principal) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT g.grant_id::text FROM break_glass_grants g WHERE g.principal_id IN (SELECT people_behind(?)) "
                + "AND g.opened_at <= now() AND g.expires_at > now() AND (g.closed_at IS NULL OR g.closed_at > now()) ORDER BY g.opened_at DESC, g.grant_id LIMIT 1")) {
            bind(ps, principal);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** {@code detail} with the live grant's id added as {@code breakGlass} when the line is ALLOWED and one is live; else {@code detail}. */
    public static <V> java.util.Map<String, Object> marked(Connection c, String principal, String outcome, java.util.Map<String, V> detail) throws SQLException {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>(detail);
        if ("ALLOWED".equals(outcome)) {
            String grant = liveGrant(c, principal);
            if (grant != null) {
                out.put("breakGlass", grant);
            }
        }
        return out;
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
