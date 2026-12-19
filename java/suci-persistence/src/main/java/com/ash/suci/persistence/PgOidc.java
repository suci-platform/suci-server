// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;

/**
 * What OpenID Connect sign-in keeps in the catalogue: the sign-ins in progress ({@code oidc_logins}, single use, so any node can finish
 * what another began), the person a provider's id belongs to ({@code principals.external_id}), and the group memberships the provider's
 * group claim gives ({@code group_members.source = 'IDP_CLAIM'}, bitemporal; memberships from SCIM or made by hand are never touched).
 */
public final class PgOidc {

    /** A sign-in in progress, taken at the callback. */
    public record Pending(String nonce, String verifier, String returnTo) {
    }

    /** What a sign-in changed in the person's groups (by group id). */
    public record GroupSync(Set<String> joined, Set<String> left) {
    }

    private final DataSource ds;

    public PgOidc(DataSource ds) {
        this.ds = ds;
    }

    public void begin(String state, String nonce, String verifier, String returnTo, Duration ttl) {
        tx(c -> {
            exec(c, "DELETE FROM oidc_logins WHERE expires_at < now()");
            exec(c, "INSERT INTO oidc_logins (state, nonce, verifier, return_to, expires_at) VALUES (?, ?, ?, ?, now() + make_interval(secs => ?))",
                    state, nonce, verifier, returnTo, (double) ttl.toSeconds());
            return null;
        });
    }

    /** The sign-in with this state, once: it is deleted whether or not it is still fresh; empty when unknown, used or expired. */
    public Optional<Pending> take(String state) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM oidc_logins WHERE state = ? RETURNING nonce, verifier, return_to, expires_at > now()")) {
                bind(ps, state);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() && rs.getBoolean(4) ? Optional.of(new Pending(rs.getString(1), rs.getString(2), rs.getString(3))) : Optional.empty();
                }
            }
        });
    }

    /** The active person whose provider id this is. */
    public Optional<String> userFor(String externalId) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT principal_id FROM principals WHERE external_id = ? AND kind = 'USER' AND active")) {
                bind(ps, externalId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
                }
            }
        });
    }

    /** A person first seen at sign-in (only when the installation allows it): no role, no group, until someone grants them. */
    public void createUser(String principalId, String displayName, String externalId) {
        tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO principals (principal_id, kind, display_name, external_id) VALUES (?, 'USER', ?, ?) "
                    + "ON CONFLICT DO NOTHING")) {
                bind(ps, principalId, displayName, externalId);
                if (ps.executeUpdate() != 1) {
                    throw new IllegalStateException("the name " + principalId + " is already taken by another account");
                }
            }
            exec(c, "INSERT INTO audit_log (principal_id, action, target, outcome, detail, node_id) VALUES ('system', 'user.created-at-sign-in', ?, "
                    + "'ALLOWED', jsonb_build_object('external_id', ?::text), 'oidc')", principalId, externalId);
            return null;
        });
    }

    /**
     * Makes the person's claim-given memberships match the provider's group claim: joins the known groups it names (groups whose
     * external_id is the provider's group id), ends the claim-given memberships it no longer names. Unknown group ids are ignored.
     */
    public GroupSync syncGroups(String principalId, Set<String> externalGroupIds) {
        return tx(c -> {
            Map<String, String> wanted = new HashMap<>();             // group id -> external id
            if (!externalGroupIds.isEmpty()) {
                try (PreparedStatement ps = c.prepareStatement("SELECT principal_id, external_id FROM principals WHERE kind = 'GROUP' AND active "
                        + "AND external_id = ANY(?)")) {
                    ps.setArray(1, c.createArrayOf("text", externalGroupIds.toArray()));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            wanted.put(rs.getString(1), rs.getString(2));
                        }
                    }
                }
            }
            List<String> current = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT group_id FROM group_members WHERE member_id = ? AND source = 'IDP_CLAIM' "
                    + "AND tx_to IS NULL AND valid_to IS NULL AND valid_from <= now()")) {
                bind(ps, principalId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        current.add(rs.getString(1));
                    }
                }
            }
            Set<String> joined = new TreeSet<>(wanted.keySet()), left = new TreeSet<>(current);
            joined.removeAll(current);
            left.removeAll(wanted.keySet());
            for (String g : joined) {
                exec(c, "INSERT INTO group_members (group_id, member_id, valid_from, source) VALUES (?, ?, now(), 'IDP_CLAIM')", g, principalId);
            }
            for (String g : left) {
                exec(c, "WITH old AS (UPDATE group_members SET tx_to = now() WHERE group_id = ? AND member_id = ? AND source = 'IDP_CLAIM' "
                        + "AND tx_to IS NULL AND valid_to IS NULL RETURNING *) INSERT INTO group_members (group_id, member_id, valid_from, valid_to, source) "
                        + "SELECT group_id, member_id, valid_from, now(), source FROM old", g, principalId);
            }
            return new GroupSync(joined, left);
        });
    }

    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T tx(Work<T> work) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                T out = work.run(c);
                c.commit();
                return out;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("sign-in storage failed: " + e.getMessage(), e);
        }
    }

    private static void exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            ps.executeUpdate();
        }
    }
}
