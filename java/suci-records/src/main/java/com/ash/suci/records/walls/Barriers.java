// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.core.keys.MasterKey;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import com.ash.suci.records.Sealed;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * What the wall, crossing and break-glass stores share: one transaction per call, the audit line (ALLOWED, DENIED or FAILED, never a reason's
 * text), who holds a permission where (roles now, through groups; a person only), and the sealing of a reason or a note. Keeps no mutable
 * state: every field is final and set once.
 */
public final class Barriers {

    private static final Logger LOG = Logger.getLogger(Barriers.class.getName());
    static final int MAX_GROUP_DEPTH = 16;
    /** The longest reason or review sentence, in characters. */
    static final int SENTENCE_MOST = 500;

    final DataSource ds;
    final String node;
    private final BiFunction<String, String, MasterKey> masters;

    /**
     * @param node    this server's node name, for audit lines
     * @param masters a key ring's master key by (provider, master_ref): seals and opens reasons and notes
     */
    public Barriers(DataSource ds, String node, BiFunction<String, String, MasterKey> masters) {
        this.ds = ds;
        this.node = node;
        this.masters = masters;
    }

    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    /**
     * One audited call in one transaction. A {@link RecordsException} other than FAILED rolls back and is audited DENIED; anything else rolls
     * back, is audited FAILED and answers in one sentence. The work writes its own ALLOWED line in its transaction.
     */
    <T> T act(String action, String target, String by, Work<T> work) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                T out = work.run(c);
                c.commit();
                return out;
            } catch (RecordsException e) {
                c.rollback();
                alone(by, action, target, e.kind() == Kind.FAILED ? "FAILED" : "DENIED");
                throw e;
            } catch (SQLException e) {
                c.rollback();
                if (String.valueOf(e.getMessage()).contains("suci: ")) {
                    // a rule the schema enforces (four eyes, one emergency at a time, a closed wall): a refusal, not a failure
                    alone(by, action, target, "DENIED");
                    throw new RecordsException(Kind.REFUSED, refusal(e), e);
                }
                LOG.log(Level.WARNING, action + " failed", e);
                alone(by, action, target, "FAILED");
                throw new RecordsException(Kind.FAILED, refusal(e), e);
            } catch (RuntimeException e) {
                c.rollback();
                LOG.log(Level.WARNING, action + " failed", e);
                alone(by, action, target, "FAILED");
                throw new RecordsException(Kind.FAILED, refusal(e), e);
            }
        } catch (SQLException e) {
            throw new RecordsException(Kind.FAILED, "The records store could not be reached.", e);
        }
    }

    /** A read in one transaction, not audited. */
    <T> T read(Work<T> work) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            c.setReadOnly(true);
            try {
                T out = work.run(c);
                c.commit();
                return out;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (RecordsException e) {
            throw e;
        } catch (SQLException e) {
            throw new RecordsException(Kind.FAILED, "The records store could not be read.", e);
        }
    }

    /** One plain sentence for a refusal the database enforces ("suci: …"), else a general one; never SQL. */
    static String refusal(Exception e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        int at = m.indexOf("suci: ");
        if (at < 0) {
            return "The records store failed.";
        }
        String s = m.substring(at + "suci: ".length()).lines().findFirst().orElse("").strip();
        if (s.isEmpty()) {
            return "The records store failed.";
        }
        s = Character.toUpperCase(s.charAt(0)) + s.substring(1);
        return s.endsWith(".") ? s : s + ".";
    }

    void audit(Connection c, String by, String action, String target, String outcome, String kind) throws SQLException {
        exec(c, "INSERT INTO audit_log (principal_id, action, target, outcome, detail, node_id) VALUES (?, ?, ?, ?, "
                + "jsonb_strip_nulls(jsonb_build_object('kind', ?::text)), ?)", by, action, target, outcome, kind, node);
    }

    private void alone(String by, String action, String target, String outcome) {
        try (Connection c = ds.getConnection()) {
            audit(c, by == null ? "anonymous" : by, action, target, outcome, null);
        } catch (SQLException e) {
            LOG.log(Level.SEVERE, "the audit log refused a line for " + action, e);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------ who is who

    /** Whether the principal is an active person (a USER): only people manage, cross, break the glass or review. */
    static boolean person(Connection c, String principal) throws SQLException {
        return principal != null && exists(c, "SELECT 1 FROM principals WHERE principal_id = ? AND kind = 'USER' AND active", principal);
    }

    /** Whether the principal is an active person or group. */
    static String kindOf(Connection c, String principal) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT kind FROM principals WHERE principal_id = ? AND active")) {
            ps.setString(1, principal);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /**
     * Whether an active person holds {@code permission} through a role (their own or a group's, now) over the node at {@code path}; the empty
     * path is the whole installation, held only by a role assigned there.
     */
    static boolean holds(Connection c, String principal, String permission, String path) throws SQLException {
        return person(c, principal) && exists(c, "WITH RECURSIVE ids(id, depth) AS (SELECT ?::text, 0 UNION SELECT gm.group_id, ids.depth + 1 "
                + "FROM group_members gm JOIN ids ON gm.member_id = ids.id WHERE gm.valid_from <= now() AND (gm.valid_to IS NULL OR gm.valid_to > now()) "
                + "AND gm.tx_to IS NULL AND ids.depth < " + MAX_GROUP_DEPTH + ") SELECT 1 FROM role_assignments ra JOIN role_permissions rp ON rp.role_id = ra.role_id "
                + "AND rp.permission = ? WHERE ra.principal_id IN (SELECT id FROM ids) AND ra.scope_path @> ?::ltree AND ra.valid_from <= now() "
                + "AND (ra.valid_to IS NULL OR ra.valid_to > now()) AND ra.tx_to IS NULL", principal, permission, path);
    }

    /** {@link #holds} over every one of the paths (none: nothing is held). */
    static boolean holdsAll(Connection c, String principal, String permission, List<String> paths) throws SQLException {
        if (paths.isEmpty()) {
            return false;
        }
        for (String p : paths) {
            if (!holds(c, principal, permission, p)) {
                return false;
            }
        }
        return true;
    }

    // -------------------------------------------------------------------------------------------------------------------------- nodes

    record Node(UUID id, CallNumber callNumber, String path) {
    }

    /** The node at a Call Number, or null. */
    static Node node(Connection c, CallNumber cn) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT node_id, ltree_path::text FROM library_nodes WHERE ltree_path = ?::ltree")) {
            ps.setString(1, cn.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Node(rs.getObject(1, UUID.class), cn, rs.getString(2)) : null;
            }
        }
    }

    /** The node with an id, or null. */
    static Node node(Connection c, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT call_number, ltree_path::text FROM library_nodes WHERE node_id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Node(id, CallNumber.parse(rs.getString(1)), rs.getString(2)) : null;
            }
        }
    }

    /** The deepest node that holds every one of these (null: only the whole installation does). */
    static CallNumber common(List<CallNumber> nodes) {
        if (nodes.isEmpty()) {
            return null;
        }
        CallNumber at = nodes.get(0);
        while (at != null && !nodes.stream().allMatch(at::contains)) {
            at = at.depth() <= 1 ? null : at.parent();
        }
        return at;
    }

    // ------------------------------------------------------------------------------------------------------------------------- sealing

    /** A reason or a note in one sentence: present, at most {@value #SENTENCE_MOST} characters, one line. */
    static String sentence(String given, String what) {
        String s = given == null ? "" : given.strip();
        if (s.isEmpty() || s.length() > SENTENCE_MOST || s.contains("\n")) {
            throw new RecordsException(Kind.INVALID, what + " is one sentence of at most " + SENTENCE_MOST + " characters.");
        }
        return s;
    }

    /**
     * Seals a sentence under a new data key bound to {@code aad}; the key is wrapped by the first active key ring's master key, and
     * {@code keyEnc} is the ring's id (length-prefixed) then the wrapped key, as a task's note is sealed.
     */
    Sealed seal(Connection c, String aad, String text) throws SQLException {
        String ring, provider, ref;
        try (PreparedStatement ps = c.prepareStatement("SELECT ring_id, provider, master_ref FROM key_rings WHERE active ORDER BY nlevel(scope_path), created_at, ring_id LIMIT 1");
                ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new RecordsException(Kind.FAILED, "There is no key ring to seal a reason with.");
            }
            ring = rs.getString(1);
            provider = rs.getString(2);
            ref = rs.getString(3);
        }
        byte[] key = Envelope.newKey();
        try {
            byte[] wrapped = masters.apply(provider, ref).wrap(key);
            byte[] id = ring.getBytes(StandardCharsets.UTF_8);
            if (id.length > 255) {
                throw new KeyException("a key ring id is too long to seal with");
            }
            byte[] sealedKey = ByteBuffer.allocate(1 + id.length + wrapped.length).put((byte) id.length).put(id).put(wrapped).array();
            return new Sealed(Envelope.seal(key, text.getBytes(StandardCharsets.UTF_8), aad), sealedKey);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** Opens what {@link #seal} sealed under the same {@code aad}; null when there is nothing. */
    String open(Connection c, String aad, byte[] enc, byte[] sealedKey) throws SQLException {
        if (enc == null || sealedKey == null || sealedKey.length < 2) {
            return null;
        }
        byte[] key = unwrap(c, sealedKey);
        try {
            return new String(Envelope.open(key, enc, aad), StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /**
     * Seals a second sentence of the same row (a review's note beside the reason) under the row's existing data key, with its own
     * {@code aad}: the row keeps one key column.
     */
    byte[] sealUnder(Connection c, byte[] sealedKey, String aad, String text) throws SQLException {
        byte[] key = unwrap(c, sealedKey);
        try {
            return Envelope.seal(key, text.getBytes(StandardCharsets.UTF_8), aad);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private byte[] unwrap(Connection c, byte[] sealedKey) throws SQLException {
        if (sealedKey == null || sealedKey.length < 2) {
            throw new RecordsException(Kind.FAILED, "This row has no key to open it with.");
        }
        int n = sealedKey[0] & 0xff;
        String ring = new String(sealedKey, 1, n, StandardCharsets.UTF_8);
        String provider, ref;
        try (PreparedStatement ps = c.prepareStatement("SELECT provider, master_ref FROM key_rings WHERE ring_id = ?")) {
            ps.setString(1, ring);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RecordsException(Kind.FAILED, "The key ring of this sealed sentence is gone.");
                }
                provider = rs.getString(1);
                ref = rs.getString(2);
            }
        }
        return masters.apply(provider, ref).unwrap(Arrays.copyOfRange(sealedKey, 1 + n, sealedKey.length));
    }

    static String b64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }

    static byte[] unb64(String s) {
        try {
            return Base64.getDecoder().decode(s == null ? "" : s);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("the change's sealed reason is not readable");
        }
    }

    /** The AAD a task's note is sealed under (the ripple's TaskNotes uses the same, so either can open it). */
    static String taskAad(UUID task) {
        return "suci-task/note/" + task;
    }

    // ------------------------------------------------------------------------------------------------------------------------ plumbing

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static OffsetDateTime ts(Instant t) {
        return t == null ? null : t.atOffset(ZoneOffset.UTC);
    }

    static Instant instant(ResultSet rs, int col) throws SQLException {
        OffsetDateTime t = rs.getObject(col, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    static void bind(PreparedStatement ps, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            ps.setObject(i + 1, args[i]);
        }
    }

    static int exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        }
    }

    static boolean exists(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** The first column of the first row as bytes, or null. */
    static byte[] bytes(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getBytes(1) : null;
            }
        }
    }

    static List<String> strings(Connection c, String sql, Object... args) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }
}
