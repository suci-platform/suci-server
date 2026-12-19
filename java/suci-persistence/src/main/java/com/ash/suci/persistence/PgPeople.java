// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * People, groups and agents as administrators see them (F-ADM, Sprint 5): who exists, their state, their groups and current roles,
 * and access keys (an agent's Library Card, or a person's key for the CLI).
 */
public final class PgPeople {

    public record Person(String id, String kind, String name, String library, boolean active, Instant createdAt, Instant deactivatedAt,
            Instant lastSignIn) {
    }

    public record Assignment(String id, String role, String scope, Instant validFrom, Instant validTo, String grantedBy) {
    }

    public record Key(String keyId, String principal, String label, String createdBy, Instant createdAt, Instant expiresAt, Instant revokedAt,
            String revokedBy, Instant lastUsedAt) {
        public boolean usable(Instant now) {
            return revokedAt == null && expiresAt.isAfter(now);
        }
    }

    /** A new key: the secret to give once ({@code suci_<keyId>_<secret>}), and its record. */
    public record Issued(String token, Key key) {
    }

    public static final class Refused extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public Refused(String message) {
            super(message);
        }
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String PERSON = "SELECT p.principal_id, p.kind, p.display_name, p.library, p.active, p.created_at, p.deactivated_at, "
            + "(SELECT max(s.created_at) FROM auth_sessions s WHERE s.principal_id = p.principal_id) FROM principals p ";
    private final DataSource ds;

    public PgPeople(DataSource ds) {
        this.ds = ds;
    }

    /** People whose id or name holds {@code q} (any, when blank), of one kind (any, when null), by id. */
    public List<Person> list(String q, String kind, int limit) {
        String like = "%" + (q == null ? "" : q.strip().toLowerCase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")) + "%";
        return people(PERSON + "WHERE (lower(p.principal_id) LIKE ? OR lower(p.display_name) LIKE ?) AND (?::text IS NULL OR p.kind = ?) "
                + "AND p.kind <> 'SERVICE' ORDER BY p.principal_id LIMIT ?", like, like, kind, kind, limit);
    }

    public Optional<Person> person(String id) {
        List<Person> one = people(PERSON + "WHERE p.principal_id = ?", id);
        return one.isEmpty() ? Optional.empty() : Optional.of(one.getFirst());
    }

    /** The groups a principal is in now. */
    /** Whether a principal is deactivated: false for one that is active, and for a name with no principal (a service's token). */
    public boolean deactivated(String id) {
        try (var c = ds.getConnection(); var ps = c.prepareStatement("SELECT NOT active FROM principals WHERE principal_id = ?")) {
            ps.setString(1, id);
            try (var rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("cannot read principals: " + e.getMessage(), e);
        }
    }

    public List<String> groups(String id) {
        return strings("SELECT group_id FROM group_members WHERE member_id = ? AND tx_to IS NULL AND valid_from <= now() AND (valid_to IS NULL OR valid_to > now()) "
                + "ORDER BY group_id", id);
    }

    /** A group's members now. */
    public List<String> members(String group) {
        return strings("SELECT member_id FROM group_members WHERE group_id = ? AND tx_to IS NULL AND valid_from <= now() AND (valid_to IS NULL OR valid_to > now()) "
                + "ORDER BY member_id", group);
    }

    /** A principal's role assignments in effect now (or starting later). */
    public List<Assignment> assignments(String id) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT r.assignment_id, r.role_id, n.call_number, r.scope_path::text, "
                + "r.valid_from, r.valid_to, r.granted_by FROM role_assignments r LEFT JOIN library_nodes n ON n.ltree_path = r.scope_path "
                + "WHERE r.principal_id = ? AND r.tx_to IS NULL AND (r.valid_to IS NULL OR r.valid_to > now()) ORDER BY r.valid_from")) {
            bind(ps, id);
            try (ResultSet rs = ps.executeQuery()) {
                List<Assignment> out = new ArrayList<>();
                while (rs.next()) {
                    String scope = rs.getString(3) != null ? rs.getString(3) : rs.getString(4).isEmpty() ? null : rs.getString(4);
                    out.add(new Assignment(rs.getString(1), rs.getString(2), scope, instant(rs.getTimestamp(5)), instant(rs.getTimestamp(6)), rs.getString(7)));
                }
                return out;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * Adds a principal in one statement: its Library (null: the platform) and, for an agent, its sponsor (the person who made it, answerable
     * for it: four eyes treats them as one person, and the agent is suspended when they leave). False when the id is taken.
     */
    public boolean add(String id, String kind, String name, String library, String sponsor) {
        if (sponsor != null && !"AGENT".equals(kind)) {
            throw new Refused("only an agent has a sponsor");
        }
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO principals (principal_id, kind, display_name, library, "
                + "sponsor) VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING")) {
            bind(ps, id, kind, name, library, sponsor);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * Whether two principals are one person for four eyes: the same principal, or one is an agent that the other sponsors or issued a key to
     * (or both are agents of one person). The rule is the schema's {@code same_person}.
     */
    public boolean samePerson(String a, String b) {
        return samePerson(ds, a, b);
    }

    static boolean samePerson(DataSource ds, String a, String b) {
        try (Connection c = ds.getConnection()) {
            return samePerson(c, a, b);
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    static boolean samePerson(Connection c, String a, String b) throws SQLException {
        if (a == null || b == null) {
            return false;
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT same_person(?, ?)")) {
            bind(ps, a, b);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /** The Library a principal belongs to (its administrators manage it). */
    public void setLibrary(String id, String library) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("UPDATE principals SET library = ? WHERE principal_id = ?")) {
            bind(ps, library, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** Deactivates (or reactivates) a principal; deactivating ends its sessions and stops its keys. */
    public void setActive(String id, boolean active) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (PreparedStatement ps = c.prepareStatement("UPDATE principals SET active = ?, deactivated_at = CASE WHEN ? THEN NULL ELSE now() END "
                        + "WHERE principal_id = ? AND kind <> 'SERVICE'")) {
                    bind(ps, active, active, id);
                    if (ps.executeUpdate() != 1) {
                        throw new Refused("there is no such principal: " + id);
                    }
                }
                if (!active) {
                    try (PreparedStatement ps = c.prepareStatement("UPDATE auth_sessions SET ended_at = now() WHERE principal_id = ? AND ended_at IS NULL")) {
                        bind(ps, id);
                        ps.executeUpdate();
                    }
                }
                try (PreparedStatement ps = c.prepareStatement("SELECT bump_epoch('library-card-scope')")) {
                    ps.execute();
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** Issues a key for a principal, good for {@code days}. */
    public Issued issueKey(String principal, String label, int days, String by) {
        byte[] id = new byte[8];
        byte[] secret = new byte[32];
        RANDOM.nextBytes(id);
        RANDOM.nextBytes(secret);
        String keyId = "ak_" + HexFormat.of().formatHex(id);
        String secretText = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        Instant expires = Instant.now().plus(Duration.ofDays(days));
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO access_keys (key_id, principal_id, secret_sha256, label, "
                + "created_by, expires_at) VALUES (?, ?, ?, ?, ?, ?)")) {
            bind(ps, keyId, principal, sha256(secretText), label, by, Timestamp.from(expires));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("cannot issue a key: " + e.getMessage(), e);
        }
        return new Issued("suci_" + keyId + "_" + secretText, key(keyId).orElseThrow());
    }

    public List<Key> keys(String principal) {
        return keyRows("SELECT key_id, principal_id, label, created_by, created_at, expires_at, revoked_at, revoked_by, last_used_at FROM access_keys "
                + "WHERE principal_id = ? ORDER BY created_at DESC", principal);
    }

    public Optional<Key> key(String keyId) {
        List<Key> one = keyRows("SELECT key_id, principal_id, label, created_by, created_at, expires_at, revoked_at, revoked_by, last_used_at FROM access_keys "
                + "WHERE key_id = ?", keyId);
        return one.isEmpty() ? Optional.empty() : Optional.of(one.getFirst());
    }

    public boolean revokeKey(String keyId, String by) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("UPDATE access_keys SET revoked_at = now(), revoked_by = ? "
                + "WHERE key_id = ? AND revoked_at IS NULL")) {
            bind(ps, by, keyId);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * The principal a presented key ({@code suci_<keyId>_<secret>}) stands for, when the key is known, its secret matches, it has not
     * expired nor been revoked, and its principal is active. Its use is noted (at most once a minute).
     */
    public Optional<String> authenticate(String token) {
        if (token == null || !token.matches("suci_ak_[0-9a-f]{16}_[A-Za-z0-9_-]{43}")) {
            return Optional.empty();
        }
        String keyId = token.substring(5, 24);
        String secret = token.substring(25);
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("UPDATE access_keys k SET last_used_at = now() FROM principals p "
                + "WHERE k.key_id = ? AND k.secret_sha256 = ? AND k.revoked_at IS NULL AND k.expires_at > now() AND p.principal_id = k.principal_id AND p.active "
                + "AND (k.last_used_at IS NULL OR k.last_used_at < now() - interval '1 minute') RETURNING k.principal_id")) {
            bind(ps, keyId, sha256(secret));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(rs.getString(1));
                }
            }
            try (PreparedStatement q = c.prepareStatement("SELECT k.principal_id FROM access_keys k JOIN principals p USING (principal_id) WHERE k.key_id = ? "
                    + "AND k.secret_sha256 = ? AND k.revoked_at IS NULL AND k.expires_at > now() AND p.active")) {
                bind(q, keyId, sha256(secret));
                try (ResultSet rs = q.executeQuery()) {
                    return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot check a key: " + e.getMessage(), e);
        }
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<Key> keyRows(String sql, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                List<Key> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(new Key(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), instant(rs.getTimestamp(5)), instant(rs.getTimestamp(6)),
                            instant(rs.getTimestamp(7)), rs.getString(8), instant(rs.getTimestamp(9))));
                }
                return out;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private List<Person> people(String sql, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                List<Person> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(new Person(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBoolean(5), instant(rs.getTimestamp(6)),
                            instant(rs.getTimestamp(7)), instant(rs.getTimestamp(8))));
                }
                return out;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private List<String> strings(String sql, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
                return out;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
