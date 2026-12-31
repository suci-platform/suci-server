// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.store;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.core.keys.MasterKey;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import com.ash.suci.records.Sealed;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * What the legal hold, retention, disposition and certificate stores share (the s17-records lane): one transaction per call, the audit line
 * (ALLOWED, DENIED or FAILED, never a title, a reason's text or a hash), who holds a permission where (roles now, through groups; a person
 * only), and the sealing of a title or a sentence. Keeps no mutable state: every field is final and set once.
 */
public final class RecordsStore {

    private static final Logger LOG = Logger.getLogger(RecordsStore.class.getName());
    static final int MAX_GROUP_DEPTH = 16;
    /** The longest title, reason or note, in characters. */
    public static final int SENTENCE_MOST = 500;

    private final DataSource ds;
    private final String node;
    private final BiFunction<String, String, MasterKey> masters;

    /**
     * @param node    this server's node name, for audit lines
     * @param masters a key ring's master key by (provider, master_ref): seals and opens titles and notes
     */
    public RecordsStore(DataSource ds, String node, BiFunction<String, String, MasterKey> masters) {
        this.ds = ds;
        this.node = node;
        this.masters = masters;
    }

    public DataSource dataSource() {
        return ds;
    }

    /** Work on one connection, in the caller's transaction. */
    @FunctionalInterface
    public interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    /**
     * One audited call in one transaction. A {@link RecordsException} other than FAILED rolls back and is audited DENIED; a rule the schema
     * enforces ("suci: …") is a refusal, audited DENIED; anything else rolls back, is audited FAILED and answers in one sentence. The work
     * writes its own ALLOWED line in its transaction.
     */
    public <T> T act(String action, String target, String by, Work<T> work) {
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

    /** A read in one read-only transaction, not audited. */
    public <T> T read(Work<T> work) {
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
            } finally {
                c.setReadOnly(false);
            }
        } catch (RecordsException e) {
            throw e;
        } catch (SQLException e) {
            throw new RecordsException(Kind.FAILED, "The records store could not be read.", e);
        }
    }

    /** One plain sentence for a refusal the database enforces ("suci: …"), else a general one; never SQL. */
    public static String refusal(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String m = t.getMessage() == null ? "" : t.getMessage();
            int at = m.indexOf("suci: ");
            if (at >= 0) {
                String s = m.substring(at + "suci: ".length()).lines().findFirst().orElse("").strip();
                if (!s.isEmpty()) {
                    s = Character.toUpperCase(s.charAt(0)) + s.substring(1);
                    return s.endsWith(".") ? s : s + ".";
                }
            }
        }
        return "The records store failed.";
    }

    /** An audit line in {@code c}'s transaction; {@code kind} names what, never a title, a reason or a hash. */
    public void audit(Connection c, String by, String action, String target, String outcome, String kind) throws SQLException {
        exec(c, "INSERT INTO audit_log (principal_id, action, target, outcome, detail, node_id) VALUES (?, ?, ?, ?, "
                + "jsonb_strip_nulls(jsonb_build_object('kind', ?::text)), ?)", by == null ? "anonymous" : by, action, target, outcome, kind, node);
    }

    /** An audit line with a count beside its kind (how many of something, never which). */
    public void audit(Connection c, String by, String action, String target, String outcome, String kind, String countName, long count) throws SQLException {
        exec(c, "INSERT INTO audit_log (principal_id, action, target, outcome, detail, node_id) VALUES (?, ?, ?, ?, "
                + "jsonb_strip_nulls(jsonb_build_object('kind', ?::text, ?::text, ?::bigint)), ?)", by == null ? "anonymous" : by, action, target, outcome, kind,
                countName, count, node);
    }

    /** An audit line in its own transaction (a refusal, after the work was rolled back). */
    public void alone(String by, String action, String target, String outcome) {
        try (Connection c = ds.getConnection()) {
            audit(c, by, action, target, outcome, null);
        } catch (SQLException e) {
            LOG.log(Level.SEVERE, "the audit log refused a line for " + action, e);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------ who is who

    /** Whether the principal is an active person (a USER): only people open matters, decide, approve or destroy. */
    public static boolean person(Connection c, String principal) throws SQLException {
        return principal != null && exists(c, "SELECT 1 FROM principals WHERE principal_id = ? AND kind = 'USER' AND active", principal);
    }

    /**
     * Whether an active person holds {@code permission} through a role (their own or a group's, now) over the node at {@code path}; the empty
     * path is the whole installation, held only by a role assigned there.
     */
    public static boolean holds(Connection c, String principal, String permission, String path) throws SQLException {
        return person(c, principal) && exists(c, "WITH RECURSIVE ids(id, depth) AS (SELECT ?::text, 0 UNION SELECT gm.group_id, ids.depth + 1 "
                + "FROM group_members gm JOIN ids ON gm.member_id = ids.id WHERE gm.valid_from <= now() AND (gm.valid_to IS NULL OR gm.valid_to > now()) "
                + "AND gm.tx_to IS NULL AND ids.depth < " + MAX_GROUP_DEPTH + ") SELECT 1 FROM role_assignments ra JOIN role_permissions rp ON rp.role_id = ra.role_id "
                + "AND rp.permission = ? WHERE ra.principal_id IN (SELECT id FROM ids) AND ra.scope_path @> ?::ltree AND ra.valid_from <= now() "
                + "AND (ra.valid_to IS NULL OR ra.valid_to > now()) AND ra.tx_to IS NULL", principal, permission, path);
    }

    /** The scope paths over which an active person holds any one of the permissions now (empty when none; '' is the installation). */
    public static List<String> scopes(Connection c, String principal, String... permissions) throws SQLException {
        if (!person(c, principal)) {
            return List.of();
        }
        return strings(c, "WITH RECURSIVE ids(id, depth) AS (SELECT ?::text, 0 UNION SELECT gm.group_id, ids.depth + 1 "
                + "FROM group_members gm JOIN ids ON gm.member_id = ids.id WHERE gm.valid_from <= now() AND (gm.valid_to IS NULL OR gm.valid_to > now()) "
                + "AND gm.tx_to IS NULL AND ids.depth < " + MAX_GROUP_DEPTH + ") SELECT DISTINCT ra.scope_path::text FROM role_assignments ra "
                + "JOIN role_permissions rp ON rp.role_id = ra.role_id AND rp.permission = ANY (?) WHERE ra.principal_id IN (SELECT id FROM ids) "
                + "AND ra.valid_from <= now() AND (ra.valid_to IS NULL OR ra.valid_to > now()) AND ra.tx_to IS NULL", principal,
                c.createArrayOf("text", permissions));
    }

    /** Whether the principal holds any one of the permissions over the whole installation. */
    public static boolean holdsAny(Connection c, String principal, String... permissions) throws SQLException {
        for (String p : permissions) {
            if (holds(c, principal, p, "")) {
                return true;
            }
        }
        return false;
    }

    /** Whether two principals are one person for four eyes (the schema's same_person: an agent and its sponsor are one). */
    public static boolean samePerson(Connection c, String a, String b) throws SQLException {
        return a != null && b != null && exists(c, "SELECT 1 WHERE same_person(?, ?)", a, b);
    }

    // -------------------------------------------------------------------------------------------------------------------------- nodes

    /** A node: its id, Call Number, ltree path and type. */
    public record Node(UUID id, CallNumber callNumber, String path, String type) {
    }

    /** The node at a Call Number, or null. */
    public static Node node(Connection c, CallNumber cn) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT node_id, ltree_path::text, node_type FROM library_nodes WHERE ltree_path = ?::ltree")) {
            ps.setString(1, cn.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Node(rs.getObject(1, UUID.class), cn, rs.getString(2), rs.getString(3)) : null;
            }
        }
    }

    /** The node with an id, or null. */
    public static Node node(Connection c, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT call_number, ltree_path::text, node_type FROM library_nodes WHERE node_id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Node(id, CallNumber.parse(rs.getString(1)), rs.getString(2), rs.getString(3)) : null;
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------- sealing

    /** A title, reason or note in one sentence: present, at most {@value #SENTENCE_MOST} characters, one line. */
    public static String sentence(String given, String what) {
        String s = given == null ? "" : given.strip();
        if (s.isEmpty() || s.length() > SENTENCE_MOST || s.contains("\n") || s.contains("\r")) {
            throw new RecordsException(Kind.INVALID, what + " is one sentence of at most " + SENTENCE_MOST + " characters.");
        }
        return s;
    }

    /**
     * Seals a sentence under a new data key bound to {@code aad}; the key is wrapped by the first active key ring's master key, and
     * {@code keyEnc} is the ring's id (length-prefixed) then the wrapped key, as a task's note and a wall's reason are sealed.
     */
    public Sealed seal(Connection c, String aad, String text) throws SQLException {
        String ring, provider, ref;
        try (PreparedStatement ps = c.prepareStatement("SELECT ring_id, provider, master_ref FROM key_rings WHERE active ORDER BY nlevel(scope_path), created_at, ring_id LIMIT 1");
                ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new RecordsException(Kind.FAILED, "There is no key ring to seal with.");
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
    public String open(Connection c, String aad, byte[] enc, byte[] sealedKey) throws SQLException {
        if (enc == null || sealedKey == null || sealedKey.length < 2) {
            return null;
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
        byte[] key = masters.apply(provider, ref).unwrap(Arrays.copyOfRange(sealedKey, 1 + n, sealedKey.length));
        try {
            return new String(Envelope.open(key, enc, aad), StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** The AAD a task's note is sealed under (the ripple's TaskNotes and the walls lane use the same, so any of them opens it). */
    public static String taskAad(UUID task) {
        return "suci-task/note/" + task;
    }

    /** Closes a task as {@code by} with one sealed sentence (a person closing a task leaves a note: tasks_note). */
    public void closeTask(Connection c, UUID task, String by, String state, String note) throws SQLException {
        Sealed s = seal(c, taskAad(task), note);
        exec(c, "UPDATE tasks SET state = ?, closed_by = ?, closed_at = now(), closed_why = 'PERSON', note_enc = ?, key_enc = ? WHERE task_id = ? AND state = 'OPEN'",
                state, by, s.enc(), s.keyEnc(), task);
    }

    // ------------------------------------------------------------------------------------------------------------------------ plumbing

    /** The database's clock, which every server shares. */
    public static Instant now(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT now()"); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return instant(rs, 1);
        }
    }

    public static OffsetDateTime ts(Instant t) {
        return t == null ? null : t.atOffset(java.time.ZoneOffset.UTC);
    }

    public static Instant instant(ResultSet rs, int col) throws SQLException {
        OffsetDateTime t = rs.getObject(col, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    public static LocalDate date(ResultSet rs, int col) throws SQLException {
        return rs.getObject(col, LocalDate.class);
    }

    public static void bind(PreparedStatement ps, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            ps.setObject(i + 1, args[i]);
        }
    }

    public static int exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        }
    }

    public static boolean exists(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** The first column of the first row as text, or null. */
    public static String one(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    public static List<String> strings(Connection c, String sql, Object... args) throws SQLException {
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

    /** A row reader. */
    @FunctionalInterface
    public interface Row<T> {
        T read(ResultSet rs) throws SQLException;
    }

    public static <T> List<T> rows(Connection c, String sql, Row<T> row, Object... args) throws SQLException {
        List<T> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(row.read(rs));
                }
            }
        }
        return out;
    }
}
