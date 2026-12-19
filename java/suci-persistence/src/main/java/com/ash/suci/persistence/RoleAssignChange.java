// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code role.assign}: a role for a principal at a node (its subtree), or over the whole installation. Every grant goes through it while
 * maker-checker is on, not only a grant to oneself. Payload {@code {"principal", "role", "scope"}} (scope a Call Number, null for the
 * whole installation). The basis is the principal's current role assignments and whether it is active, so a role granted, ended or a
 * principal deactivated after the proposal makes the change stale.
 */
public final class RoleAssignChange implements ChangeHandler {

    public static final String KIND = "role.assign";

    public static String payload(String principal, String role, CallNumber scope) {
        return FlatJson.object("principal", FlatJson.quote(principal), "role", FlatJson.quote(role), "scope",
                FlatJson.quote(scope == null ? null : scope.toString()));
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        String s = FlatJson.text(FlatJson.read(payloadJson), "scope");
        return s == null || s.isBlank() ? null : CallNumber.parse(s);
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.of(principal(FlatJson.read(payloadJson)));
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        Map<String, Object> p = FlatJson.read(payloadJson);
        String principal = principal(p), role = role(p);
        CallNumber scope = scope(payloadJson);
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM principals WHERE principal_id = ? AND active")) {
            bind(ps, principal);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("there is no active principal " + principal);
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM roles WHERE role_id = ?")) {
            bind(ps, role);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("there is no role " + role);
                }
            }
        }
        List<String> before = held(c, principal);
        List<String> after = new ArrayList<>(before);
        after.add(line(role, scope == null ? null : scope.toString()));
        String where = scope == null ? "over the whole installation" : "at " + scope;
        return new Description("Grant " + role + " to " + principal + " " + where,
                FlatJson.object("before", FlatJson.object("principal", FlatJson.quote(principal), "roles", FlatJson.array(before)),
                        "after", FlatJson.object("principal", FlatJson.quote(principal), "roles", FlatJson.array(after))));
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        String principal = principal(FlatJson.read(payloadJson));
        StringBuilder b = new StringBuilder("role.assign/1\n");
        try (PreparedStatement ps = c.prepareStatement("SELECT active FROM principals WHERE principal_id = ?")) {
            bind(ps, principal);
            try (ResultSet rs = ps.executeQuery()) {
                b.append("active=").append(rs.next() ? rs.getBoolean(1) : "missing").append('\n');
            }
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT assignment_id::text || '|' || role_id || '|' || scope_path::text || '|' || valid_from::text "
                + "|| '|' || COALESCE(valid_to::text, '') FROM role_assignments WHERE principal_id = ? AND tx_to IS NULL "
                + "AND (valid_to IS NULL OR valid_to > now()) ORDER BY 1")) {
            bind(ps, principal);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    b.append(rs.getString(1)).append('\n');
                }
            }
        }
        return sha256(b.toString());
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        Map<String, Object> p = FlatJson.read(payloadJson);
        Applying change = ChangeHandler.applying(c);
        // a refusal here (separation of duties, a principal gone) fails the change with its own sentence
        PgAccessControl.assign(c, principal(p), role(p), scope(payloadJson), Instant.now(), approver, change.changeId());
        try (PreparedStatement ps = c.prepareStatement("SELECT bump_epoch('acl'), bump_epoch('library-card-scope')")) {
            ps.execute();
        }
    }

    /** What the principal holds now, one {@code role @ scope} line each, for the approver's diff. */
    private static List<String> held(Connection c, String principal) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT ra.role_id, n.call_number FROM role_assignments ra LEFT JOIN library_nodes n "
                + "ON n.ltree_path = ra.scope_path AND nlevel(ra.scope_path) > 0 WHERE ra.principal_id = ? AND ra.tx_to IS NULL "
                + "AND ra.valid_from <= now() AND (ra.valid_to IS NULL OR ra.valid_to > now()) ORDER BY 2 NULLS FIRST, 1")) {
            bind(ps, principal);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(line(rs.getString(1), rs.getString(2)));
                }
            }
        }
        return out;
    }

    private static String line(String role, String scope) {
        return role + " @ " + (scope == null ? "the whole installation" : scope);
    }

    private static String principal(Map<String, Object> p) {
        String s = FlatJson.text(p, "principal");
        if (s == null || s.isBlank()) {
            throw new IllegalArgumentException("a role is granted to a principal");
        }
        return s;
    }

    private static String role(Map<String, Object> p) {
        String s = FlatJson.text(p, "role");
        if (s == null || s.isBlank()) {
            throw new IllegalArgumentException("a grant names its role");
        }
        return s;
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
