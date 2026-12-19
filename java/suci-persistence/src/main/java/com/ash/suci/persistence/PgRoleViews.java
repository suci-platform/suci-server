// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;
import static com.ash.suci.persistence.PgAccessControl.instant;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * What the Roles page shows, in one answer: the role catalogue, who holds a role at a node and why (assigned here, inherited from an
 * ancestor, or held further down), and the role requests waiting for a second person.
 */
public final class PgRoleViews {

    public record Role(String id, String name, String level, String description, List<String> permissions) {
    }

    /** {@code relation}: HERE, INHERITED (from {@code scope}) or BELOW. A null scope is the whole installation. */
    public record Holder(UUID assignmentId, String principal, String displayName, String role, String level, String scope, String relation,
            Instant validFrom, Instant validTo, String grantedBy) {
    }

    public record Request(UUID changeId, String principal, String role, String scope, String proposedBy, Instant proposedAt, String reason) {
    }

    private final DataSource ds;

    public PgRoleViews(DataSource ds) {
        this.ds = ds;
    }

    public List<Role> roles() {
        List<Role> out = new ArrayList<>();
        query("SELECT r.role_id, r.display_name, r.level, r.description, coalesce(array_agg(rp.permission ORDER BY rp.permission) "
                + "FILTER (WHERE rp.permission IS NOT NULL), '{}') FROM roles r LEFT JOIN role_permissions rp ON rp.role_id = r.role_id "
                + "GROUP BY r.role_id ORDER BY r.level, array_position(ARRAY['reader','writer','curator','admin','system-admin','compliance-officer',"
                + "'auditor','key-custodian','examiner','agent'], r.role_id) NULLS LAST, r.role_id",
                rs -> out.add(new Role(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), List.of((String[]) rs.getArray(5).getArray()))));
        return out;
    }

    /** Current holders at a node path ({@code ""} for the whole installation: everyone, as HERE or BELOW). */
    public List<Holder> holders(String ltree) {
        List<Holder> out = new ArrayList<>();
        query("SELECT ra.assignment_id, ra.principal_id, p.display_name, ra.role_id, r.level, "
                + "(SELECT n.call_number FROM library_nodes n WHERE n.ltree_path = ra.scope_path), "
                + "CASE WHEN ra.scope_path = ?::ltree THEN 'HERE' WHEN ra.scope_path @> ?::ltree THEN 'INHERITED' ELSE 'BELOW' END, "
                + "ra.valid_from, ra.valid_to, ra.granted_by FROM role_assignments ra JOIN principals p ON p.principal_id = ra.principal_id "
                + "JOIN roles r ON r.role_id = ra.role_id WHERE ra.tx_to IS NULL AND (ra.valid_to IS NULL OR ra.valid_to > now()) "
                + "AND (ra.scope_path @> ?::ltree OR ra.scope_path <@ ?::ltree) ORDER BY 7, nlevel(ra.scope_path), ra.role_id, ra.principal_id",
                rs -> out.add(new Holder(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getString(7), instant(rs, 8), instant(rs, 9), rs.getString(10))), ltree, ltree, ltree, ltree);
        return out;
    }

    /** One current assignment: its role, and its scope's Call Number ({@code ""} for the whole installation). */
    public Optional<String[]> assignment(UUID id) {
        List<String[]> out = new ArrayList<>();
        query("SELECT ra.role_id, coalesce(n.call_number, '') FROM role_assignments ra LEFT JOIN library_nodes n ON n.ltree_path = ra.scope_path "
                + "WHERE ra.assignment_id = ? AND ra.tx_to IS NULL",
                rs -> out.add(new String[] {rs.getString(1), rs.getString(2)}), id);
        return out.stream().findFirst();
    }

    /** The change that made an assignment (an approved role.assign), if it is still current. */
    public Optional<UUID> assignmentOf(UUID changeId) {
        List<UUID> out = new ArrayList<>();
        query("SELECT assignment_id FROM role_assignments WHERE change_id = ? AND tx_to IS NULL ORDER BY tx_from DESC LIMIT 1",
                rs -> out.add(rs.getObject(1, UUID.class)), changeId);
        return out.stream().findFirst();
    }

    /** Role grants waiting for a second person at or below the node ({@code ""}: everywhere); none that has expired. */
    public List<Request> requests(String ltree) {
        List<Request> out = new ArrayList<>();
        query("SELECT change_id, payload->>'principal', payload->>'role', payload->>'scope', proposed_by, proposed_at, reason FROM admin_changes "
                + "WHERE kind = 'role.assign' AND state = 'PROPOSED' AND expires_at > now() AND (scope_path IS NULL OR scope_path <@ ?::ltree) "
                + "ORDER BY proposed_at", rs -> out.add(new Request(rs.getObject(1, UUID.class),
                rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), instant(rs, 6), rs.getString(7))), ltree);
        return out;
    }

    interface Row {
        void read(ResultSet rs) throws SQLException;
    }

    private void query(String sql, Row row, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    row.read(rs);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("roles could not be read: " + e.getMessage(), e);
        }
    }
}
