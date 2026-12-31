// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;
import static com.ash.suci.persistence.PgAccessControl.instant;

import com.ash.suci.core.identity.AuthSession;
import com.ash.suci.core.identity.Identities;
import com.ash.suci.core.identity.IdentityException;
import com.ash.suci.core.identity.Passwords;
import com.ash.suci.core.identity.UserProfile;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Users, passwords and sessions in PostgreSQL ({@code principal_passwords}, {@code auth_sessions}). A profile's roles and powers are the
 * principal's current role assignments (any scope); {@code admin} is the server's answer: it holds a permission of area ADMIN.
 */
public final class PgIdentities implements Identities {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String DUMMY = Passwords.hash("timing-equaliser-not-a-password");
    private static final String CURRENT_ROLES = "SELECT DISTINCT ra.role_id, rp.permission, p.area FROM role_assignments ra "
            + "LEFT JOIN role_permissions rp ON rp.role_id = ra.role_id LEFT JOIN permissions p ON p.permission = rp.permission "
            + "WHERE ra.principal_id = ? AND ra.tx_to IS NULL AND ra.valid_from <= now() AND (ra.valid_to IS NULL OR ra.valid_to > now())";

    private final DataSource ds;
    /** S18: whether this server runs under the demo mark ({@code suci.demo}); a demo password signs in only then. */
    private final boolean demo;

    public PgIdentities(DataSource ds) {
        this(ds, false);
    }

    public PgIdentities(DataSource ds, boolean demo) {
        this.ds = ds;
        this.demo = demo;
    }

    @Override
    public Optional<UserProfile> verify(String username, String password) {
        // a demo password is not there at all without the demo mark: the same work as for an unknown user, the same answer
        Optional<String> hash = one("SELECT pw.hash FROM principal_passwords pw JOIN principals p USING (principal_id) "
                + "WHERE p.principal_id = ? AND p.active AND p.kind = 'USER' AND (? OR NOT pw.demo)", rs -> rs.getString(1), username, demo);
        boolean ok = Passwords.matches(password, hash.orElse(DUMMY)) && hash.isPresent();   // the same work for unknown users
        return ok ? profile(username) : Optional.empty();
    }

    @Override
    public void setPassword(String username, String password, boolean mustChange) {
        String hash = Passwords.hash(password);
        if (count("INSERT INTO principal_passwords (principal_id, hash, must_change) SELECT principal_id, ?, ? FROM principals "
                + "WHERE principal_id = ? AND kind = 'USER' ON CONFLICT (principal_id) DO UPDATE SET hash = EXCLUDED.hash, "
                + "must_change = EXCLUDED.must_change, changed_at = now(), demo = FALSE", hash, mustChange, username) != 1) {
            throw new IdentityException("not a user: " + username);
        }
    }

    @Override
    public void setDemoPassword(String username, String password) {
        if (!demo) {
            throw new IdentityException("demo passwords are made only under the demo mark (suci.demo)");
        }
        String hash = Passwords.hash(password);
        if (count("INSERT INTO principal_passwords (principal_id, hash, must_change, demo) SELECT principal_id, ?, FALSE, TRUE FROM principals "
                + "WHERE principal_id = ? AND kind = 'USER' AND active ON CONFLICT (principal_id) DO UPDATE SET hash = EXCLUDED.hash, "
                + "must_change = FALSE, changed_at = now(), demo = TRUE", hash, username) != 1) {
            throw new IdentityException("not an active user: " + username);
        }
    }

    @Override
    public List<String> demoUsernames() {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT pw.principal_id FROM principal_passwords pw JOIN principals p USING (principal_id) "
                     + "WHERE pw.demo AND p.active AND p.kind = 'USER' ORDER BY 1")) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        } catch (SQLException e) {
            throw new IdentityException("reading the demo accounts failed: " + e.getMessage(), e);
        }
    }

    @Override
    public Optional<UserProfile> profile(String username) {
        record Head(String name, String kind, boolean mustChange) {
        }
        Optional<Head> head = one("SELECT p.display_name, p.kind, COALESCE(pw.must_change, FALSE) FROM principals p "
                + "LEFT JOIN principal_passwords pw USING (principal_id) WHERE p.principal_id = ? AND p.active",
                rs -> new Head(rs.getString(1), rs.getString(2), rs.getBoolean(3)), username);
        if (head.isEmpty()) {
            return Optional.empty();
        }
        List<String> roles = new ArrayList<>(), powers = new ArrayList<>();
        boolean[] admin = {false};
        all(CURRENT_ROLES, rs -> {
            String role = rs.getString(1), permission = rs.getString(2);
            if (!roles.contains(role)) {
                roles.add(role);
            }
            if (permission != null && !powers.contains(permission)) {
                powers.add(permission);
            }
            admin[0] |= "ADMIN".equals(rs.getString(3));
            return null;
        }, username);
        roles.sort(null);
        powers.sort(null);
        Head h = head.get();
        return Optional.of(new UserProfile(username, h.name(), h.kind(), roles, powers, admin[0], h.mustChange()));
    }

    @Override
    public AuthSession openSession(String username, Duration length) {
        byte[] id = new byte[32];
        RANDOM.nextBytes(id);
        return one("INSERT INTO auth_sessions (session_id, principal_id, expires_at) VALUES (?, ?, now() + ? * interval '1 second') "
                + "RETURNING session_id, principal_id, created_at, expires_at", PgIdentities::session,
                Base64.getUrlEncoder().withoutPadding().encodeToString(id), username, length.toSeconds()).orElseThrow();
    }

    @Override
    public Optional<AuthSession> session(String sessionId) {
        return one("SELECT s.session_id, s.principal_id, s.created_at, s.expires_at FROM auth_sessions s JOIN principals p USING (principal_id) "
                + "WHERE s.session_id = ? AND s.ended_at IS NULL AND s.expires_at > now() AND p.active", PgIdentities::session, sessionId);
    }

    @Override
    public void endSession(String sessionId) {
        count("UPDATE auth_sessions SET ended_at = now() WHERE session_id = ? AND ended_at IS NULL", sessionId);
    }

    @Override
    public List<String> seededUsernames() {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT DISTINCT target FROM audit_log WHERE action = 'user.seeded' ORDER BY 1")) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        } catch (SQLException e) {
            throw new IdentityException("reading the seeded accounts failed: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean seedAccountsIfEmpty(List<SeedAccount> accounts) {
        List<String> hashes = accounts.stream().map(a -> Passwords.hash(a.password())).toList();   // slow on purpose: before the transaction
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (Statement st = c.createStatement()) {
                    st.execute("SELECT pg_advisory_xact_lock(hashtext('suci.identity.seed'))");   // one node seeds; the others then see it
                    try (ResultSet rs = st.executeQuery("SELECT EXISTS (SELECT 1 FROM principal_passwords)")) {
                        rs.next();
                        if (rs.getBoolean(1)) {
                            c.rollback();
                            return false;
                        }
                    }
                }
                for (int i = 0; i < accounts.size(); i++) {
                    SeedAccount a = accounts.get(i);
                    String username = a.username();
                    exec(c, "INSERT INTO principals (principal_id, kind, display_name) VALUES (?, 'USER', ?) "
                            + "ON CONFLICT (principal_id) DO UPDATE SET active = TRUE, deactivated_at = NULL", username, a.displayName());
                    // S18 review B1: under the demo mark the first accounts are demo accounts too, so they sign in only while the mark is on
                    exec(c, "INSERT INTO principal_passwords (principal_id, hash, demo) VALUES (?, ?, ?)", username, hashes.get(i), demo);
                    for (String role : a.roles()) {                          // the whole installation: the empty path contains every node
                        exec(c, "INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) "
                                + "VALUES (?, ?, ''::ltree, now(), 'system:seed')", username, role);
                    }
                    exec(c, "INSERT INTO audit_log (principal_id, action, target, outcome, detail, node_id) VALUES ('system', 'user.seeded', ?, 'ALLOWED', "
                            + "'{\"why\":\"seeded at first start: no account had a password\"}'::jsonb, 'seed')", username);
                }
                c.commit();
                return true;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IdentityException("seeding the first administrator failed: " + e.getMessage(), e);
        }
    }

    private static void exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            ps.executeUpdate();
        }
    }

    private static AuthSession session(ResultSet rs) throws SQLException {
        return new AuthSession(rs.getString(1), rs.getString(2), instant(rs, 3), instant(rs, 4));
    }

    interface Row<T> {
        T read(ResultSet rs) throws SQLException;
    }

    private <T> Optional<T> one(String sql, Row<T> row, Object... args) {
        List<T> out = all(sql, row, args);
        return out.isEmpty() ? Optional.empty() : Optional.ofNullable(out.getFirst());
    }

    private <T> List<T> all(String sql, Row<T> row, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            List<T> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(row.read(rs));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IdentityException("identity storage failed: " + e.getMessage(), e);
        }
    }

    private int count(String sql, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IdentityException("identity storage failed: " + e.getMessage(), e);
        }
    }
}
