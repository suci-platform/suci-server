// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.core.keys.EditionKeys;
import com.ash.suci.core.keys.EncryptionMode;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.core.keys.MasterKey;
import com.ash.suci.core.keys.Protection;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import javax.sql.DataSource;

/**
 * Edition keys in PostgreSQL ({@code key_rings}, {@code edition_keys}, {@code encryption_policies}). Data keys are stored only wrapped;
 * the master key is resolved per ring (provider, reference) and never stored. Unwrapped keys are not cached: a shredded key stops
 * opening on every node at once.
 */
public final class PgEditionKeys implements EditionKeys {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final DataSource ds;
    private final BiFunction<String, String, MasterKey> masters;

    /** {@code masters}: (provider, master reference) to the ring's master key (a KMS / HSM client, or a local key file in development). */
    /**
     * Removes shredded Editions' graphs from the graph store, inside the shredding transaction (so a graph never outlives its key). Given
     * the Editions' graph IRIs; it neither commits nor rolls back.
     */
    public interface GraphShredder {
        void drop(Connection c, List<String> graphIris) throws SQLException;
    }

    private volatile GraphShredder graphs = (c, iris) -> {
    };

    /** Wired at start with the graph store's writer. */
    public void onShred(GraphShredder graphs) {
        this.graphs = graphs;
    }

    /**
     * How long a shred waits for the graph store's locks before it gives everything back and tries again (S9 gate, Sprint 10). Dropping a
     * graph takes the term dictionary's lock exclusively, and a bulk load holds it shared for the whole load: a shred that simply waited
     * would hold its key row the while, and every Dock graph write queued behind its exclusive request would wait too.
     */
    private volatile Duration termLockWait = Duration.ofSeconds(5);
    private volatile int shredAttempts = 6;

    /**
     * What the person who asked hears when a hold refuses a destruction (S17 §3): the same sentence whichever matter holds and however many.
     * Only a holder of {@code hold.manage} is told the matters' codes, by the records lane, never here.
     */
    public static final String LEGAL_HOLD = "Refused: under legal hold.";

    /** Sets the wait for the graph store's locks and the attempts before a shred gives up (operations, tests). */
    public PgEditionKeys shredRetry(Duration wait, int attempts) {
        if (wait.isNegative() || wait.isZero() || attempts < 1) {
            throw new IllegalArgumentException("a positive wait and at least one attempt");
        }
        this.termLockWait = wait;
        this.shredAttempts = attempts;
        return this;
    }

    /** The graph store's locks were not free within the wait: the shred's transaction was rolled back. */
    static final class GraphStoreBusy extends RuntimeException {
        private static final long serialVersionUID = 1L;

        GraphStoreBusy(Throwable cause) {
            super("the graph store is busy", cause);
        }
    }

    public PgEditionKeys(DataSource ds, BiFunction<String, String, MasterKey> masters) {
        this.ds = ds;
        this.masters = masters;
    }

    @Override
    public EncryptionMode modeAt(CallNumber at) {
        return one("SELECT ep.mode FROM encryption_policies ep JOIN library_nodes n USING (node_id) WHERE n.ltree_path @> ?::ltree "
                + "ORDER BY nlevel(n.ltree_path) DESC LIMIT 1", rs -> EncryptionMode.valueOf(rs.getString(1)), at.ltree())
                .orElse(EncryptionMode.REQUIRED);
    }

    /** The mode a node sets itself, if it does. */
    public Optional<EncryptionMode> ownMode(CallNumber at) {
        return one("SELECT ep.mode FROM encryption_policies ep JOIN library_nodes n USING (node_id) WHERE n.call_number = ?",
                rs -> EncryptionMode.valueOf(rs.getString(1)), at.toString());
    }

    @Override
    public void setMode(CallNumber node, EncryptionMode mode, String by, UUID changeId) {
        EncryptionMode inherited = node.depth() > 1 ? modeAt(node.parent()) : EncryptionMode.REQUIRED;
        if (mode.looserThan(inherited) && changeId == null) {
            throw new KeyException("loosening encryption from " + inherited + " to " + mode + " at " + node + " needs an approved change");
        }
        if (count("INSERT INTO encryption_policies (node_id, mode, set_by, change_id) SELECT node_id, ?, ?, ? FROM library_nodes "
                + "WHERE ltree_path = ?::ltree ON CONFLICT (node_id) DO UPDATE SET mode = EXCLUDED.mode, set_by = EXCLUDED.set_by, "
                + "change_id = EXCLUDED.change_id, set_at = now()", mode.name(), by, changeId, node.ltree()) != 1) {
            throw new KeyException("no such node: " + node);
        }
    }

    @Override
    public Protection decide(CallNumber at, boolean wantEncrypted, boolean personalData) {
        EncryptionMode mode = modeAt(at);
        if (personalData) {
            if (mode == EncryptionMode.NONE) {
                throw new KeyException("personal data must be encrypted (it could not be erased otherwise); " + at + " has encryption NONE");
            }
            return Protection.ENVELOPE;
        }
        return switch (mode) {
            case REQUIRED -> Protection.ENVELOPE;
            case NONE -> Protection.NONE;
            case OPTIONAL -> wantEncrypted ? Protection.ENVELOPE : Protection.NONE;
        };
    }

    @Override
    public EditionKey newEditionKey(CallNumber at) {
        return create(at, "EDITION", null);
    }

    @Override
    public EditionKey subjectKey(String subjectRef, CallNumber at) {
        Optional<String> existing = one("SELECT key_id FROM edition_keys WHERE key_scope = 'SUBJECT' AND subject_ref = ? AND state = 'ACTIVE'",
                rs -> rs.getString(1), subjectRef);
        if (existing.isPresent()) {
            return open(existing.get());
        }
        if (one("SELECT 1 FROM edition_keys WHERE key_scope = 'SUBJECT' AND subject_ref = ? AND state = 'DESTROYED'", rs -> 1, subjectRef).isPresent()) {
            throw new KeyException("this data subject's key was destroyed (erased); new content about them needs a review first");
        }
        try {
            return create(at, "SUBJECT", subjectRef);
        } catch (KeyException e) {                       // another node created it first: use theirs
            return open(one("SELECT key_id FROM edition_keys WHERE key_scope = 'SUBJECT' AND subject_ref = ? AND state = 'ACTIVE'",
                    rs -> rs.getString(1), subjectRef).orElseThrow(() -> e));
        }
    }

    private EditionKey create(CallNumber at, String scope, String subject) {
        record Ring(String id, String provider, String ref) {
        }
        Ring ring = one("SELECT ring_id, provider, master_ref FROM key_rings WHERE active AND scope_path @> ?::ltree "
                + "ORDER BY nlevel(scope_path) DESC, created_at DESC LIMIT 1", rs -> new Ring(rs.getString(1), rs.getString(2), rs.getString(3)), at.ltree())
                .orElseThrow(() -> new KeyException("no active key ring covers " + at));
        byte[] id = new byte[16];
        RANDOM.nextBytes(id);
        String keyId = "k-" + Base64.getUrlEncoder().withoutPadding().encodeToString(id);
        byte[] dataKey = Envelope.newKey();
        byte[] wrapped = masters.apply(ring.provider(), ring.ref()).wrap(dataKey);
        count("INSERT INTO edition_keys (key_id, ring_id, key_scope, subject_ref, wrapped_key) VALUES (?, ?, ?, ?, ?)",
                keyId, ring.id(), scope, subject, wrapped);
        return new EditionKey(keyId, dataKey);
    }

    @Override
    public EditionKey open(String keyId) {
        record Wrapped(byte[] key, String state, String provider, String ref) {
        }
        Wrapped w = one("SELECT k.wrapped_key, k.state, r.provider, r.master_ref FROM edition_keys k JOIN key_rings r USING (ring_id) WHERE k.key_id = ?",
                rs -> new Wrapped(rs.getBytes(1), rs.getString(2), rs.getString(3), rs.getString(4)), keyId)
                .orElseThrow(() -> new KeyException("no such key: " + keyId));
        if (!"ACTIVE".equals(w.state())) {
            throw new KeyException("key " + keyId + " was destroyed: the content it protected is erased");
        }
        return new EditionKey(keyId, masters.apply(w.provider(), w.ref()).unwrap(w.key()));
    }

    @Override
    public Optional<String> state(String keyId) {
        return one("SELECT state FROM edition_keys WHERE key_id = ?", rs -> rs.getString(1), keyId);
    }

    /** What a refused authority hears (S17 review L13): every destruction has three different people and an approved reason. */
    public static final String THREE_PEOPLE = "Destroying a key needs an approved key.shred, disposition or erasure, and three different people.";

    /**
     * What one shred did, given to the caller's {@link Finish} inside the shredding transaction: the key, its Editions, when the wrapped key
     * was wiped (the database's clock), and how many derived rows went, by kind (named as a certificate may name them: {@code chunks},
     * {@code facts}, never a word for text or a hash).
     */
    public record Shred(String keyId, List<UUID> cards, java.time.Instant wipedAt, java.util.Map<String, Long> removed) {
        public Shred {
            cards = List.copyOf(cards);
            removed = java.util.Map.copyOf(removed);
        }
    }

    /**
     * Work done in the shredding transaction after the key is destroyed and every copy cleared, before the commit (a certificate and the
     * item or erased Edition marked DESTROYED, S17 §5): it all commits together or not at all. Throwing rolls the whole shred back.
     */
    @FunctionalInterface
    public interface Finish {
        void run(Connection c, Shred shred) throws SQLException;
    }

    /**
     * Crypto-shredding with the three seats of a destruction (ruling 5, S17 review L13). {@code changeId} is one of: an approved
     * {@code key.shred} change naming this key ({@code payload.keyId}) whose proposer, approver and {@code by} are three different people; an
     * approved disposition item ({@code disposition_items.change_id}) of every Edition under the key, decided, approved and now destroyed by
     * three different people; or an approved erasure request ({@code erasure_requests.change_id}) naming every Edition under the key, with its
     * proposer, approver and {@code by} three different people. Anything else is refused with {@link #THREE_PEOPLE}.
     */
    @Override
    public void destroy(String keyId, String by, UUID changeId) {
        destroy(keyId, by, changeId, null);
    }

    /** {@link #destroy(String, String, UUID)}, then {@code finish} in the same transaction; what was shredded. */
    public Shred destroy(String keyId, String by, UUID changeId, Finish finish) {
        if (changeId == null) {
            throw new KeyException("destroying a key needs an approved change");
        }
        for (int attempt = 1; ; attempt++) {
            try {
                return destroyOnce(keyId, by, changeId, finish);
            } catch (GraphStoreBusy e) {
                if (attempt >= shredAttempts) {
                    throw new KeyException("The graph store stayed busy with a bulk load, so the key was not destroyed; try again when the load ends.", e);
                }
                try {
                    Thread.sleep(Math.min(30_000L, 1_000L << Math.min(attempt, 5)));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new KeyException("The shred was interrupted, so the key was not destroyed.", ie);
                }
            }
        }
    }

    private Shred destroyOnce(String keyId, String by, UUID changeId, Finish finish) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                String state = query(c, "SELECT state FROM edition_keys WHERE key_id = ? FOR UPDATE", rs -> rs.getString(1), keyId)
                        .stream().findFirst().orElseThrow(() -> new KeyException("no such key: " + keyId));
                if (!"ACTIVE".equals(state)) {
                    throw new KeyException("key " + keyId + " is already destroyed");
                }
                authorised(c, keyId, by, changeId);
                // a hold is judged here, in the destroying transaction and under the key's row lock, from the open matters themselves
                // (card_held, S17 §0), never from the HELD/UNHELD events a matcher writes later: a matter opened one instant before wins
                List<UUID> held = query(c, "SELECT cc.card_id FROM catalog_cards cc WHERE cc.key_id = ? AND card_held(cc.card_id)",
                        rs -> rs.getObject(1, UUID.class), keyId);
                if (!held.isEmpty()) {
                    throw new KeyException(LEGAL_HOLD);
                }
                java.time.Instant wiped = query(c, "UPDATE edition_keys SET wrapped_key = NULL, state = 'DESTROYED', destroyed_at = now(), destroyed_by = ?, "
                        + "change_id = ? WHERE key_id = ? RETURNING destroyed_at", rs -> rs.getObject(1, java.time.OffsetDateTime.class).toInstant(), by, changeId, keyId)
                        .getFirst();
                exec(c, "INSERT INTO edition_events (card_id, kind, actor, detail) SELECT card_id, 'SHREDDED', ?, jsonb_build_object('keyId', ?::text, "
                        + "'changeId', ?::text) FROM catalog_cards WHERE key_id = ?", by, keyId, changeId.toString(), keyId);
                // what quotes the content goes with the key: the Editions' graphs, the bodies of their graph changes, their holds' reports
                List<UUID> cards = query(c, "SELECT card_id FROM catalog_cards WHERE key_id = ? ORDER BY card_id", rs -> rs.getObject(1, UUID.class), keyId);
                // every graph of the card: its Edition graph and its Domain KG slices, as the route step named them and as the graph store
                // holds them (the store's rows also hold the mention slices), dropped earlier or not, so every change body that quoted the
                // Edition is emptied (dropping a graph already dropped does nothing)
                String slices = "SELECT sl->>'graph' FROM saga_steps s CROSS JOIN LATERAL jsonb_array_elements(CASE WHEN jsonb_typeof(s.detail->'slices') "
                        + "= 'array' THEN s.detail->'slices' ELSE '[]'::jsonb END) sl WHERE s.step = 'route' AND sl->>'graph' IS NOT NULL "
                        + "AND s.card_id IN (SELECT card_id FROM catalog_cards WHERE key_id = ?) "
                        + "UNION SELECT g.iri FROM rdf_graphs g WHERE g.card_id IN (SELECT card_id FROM catalog_cards WHERE key_id = ?)";
                List<String> iris = query(c, "SELECT cc.edition_graph_uri FROM catalog_cards cc WHERE cc.key_id = ? AND EXISTS (SELECT 1 FROM saga_steps s "
                        + "WHERE s.card_id = cc.card_id AND s.step = 'graph') UNION " + slices + " ORDER BY 1", rs -> rs.getString(1), keyId, keyId, keyId);
                if (!iris.isEmpty()) {
                    dropBounded(c, iris);
                }
                exec(c, "UPDATE graph_outbox SET body = ''::bytea WHERE kind <> 'DROP_GRAPH' AND octet_length(body) > 0 "
                        + "AND (graph_iri IN (SELECT edition_graph_uri FROM catalog_cards WHERE key_id = ?) OR graph_iri = ANY(?))", keyId,
                        iris.toArray(String[]::new));
                PgHoldShelf.emptyReports(c, cards);
                java.util.Map<String, Long> removed = new java.util.TreeMap<>(eraseDerivedCounted(c, cards));
                removed.put("graphs", (long) iris.size());
                Shred shred = new Shred(keyId, cards, wiped, removed);
                if (finish != null) {
                    finish.run(c, shred);
                }
                c.commit();
                return shred;
            } catch (RuntimeException | SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new KeyException("key storage failed: " + e.getMessage(), e);
        }
    }

    /** Drops the graphs with a bound wait for the graph store's locks; past it, {@link GraphStoreBusy} (the caller rolls back and retries). */
    private void dropBounded(Connection c, List<String> iris) throws SQLException {
        String before = query(c, "SELECT current_setting('lock_timeout')", rs -> rs.getString(1)).getFirst();
        query(c, "SELECT set_config('lock_timeout', ?, true)", rs -> rs.getString(1), termLockWait.toMillis() + "ms");
        try {
            graphs.drop(c, iris);
        } catch (SQLException | RuntimeException e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof SQLException q && "55P03".equals(q.getSQLState())) {     // lock_not_available
                    throw new GraphStoreBusy(e);
                }
            }
            throw e;
        }
        query(c, "SELECT set_config('lock_timeout', ?, true)", rs -> rs.getString(1), before);
    }

    /**
     * Everything taken out of the Editions' text goes with the key: extractions (front matter, tables, identifiers, amounts), facts, chunks
     * and their vectors (an embedding is a summary of the text), Tier 3's calls, the sealed question and answer of every Librarian answer
     * given one of its passages, and (Sprint 16) every diff it is in, the references and sealed notes of the ripple tasks it started and the
     * stale-answer notices of its ripples (a passage's chunk_sha256 is a fingerprint of its text). Sprint 17: its DSAR hits, the notes of its
     * disposition items and workflow runs, and its review, disposition and DSAR tasks. Only the counts and hashes in the saga's step details,
     * the answers' hashes, the ids of ripple runs and tasks, certificates, disposition items and legal matters remain, as proof.
     */
    static void eraseDerived(Connection c, String keyId) throws SQLException {
        eraseDerived(c, query(c, "SELECT card_id FROM catalog_cards WHERE key_id = ? ORDER BY card_id", rs -> rs.getObject(1, UUID.class), keyId));
    }

    /**
     * {@link #eraseDerived(Connection, String)} for these cards, chosen by card and not by key (Sprint 10): an Edition with protection NONE has
     * no key, and whatever purges one must still take everything read out of it. Every table is selected by {@code card_id}, so a row a
     * later sprint adds under another key column is not missed here.
     */
    public static void eraseDerived(Connection c, java.util.Collection<UUID> cards) throws SQLException {
        eraseDerivedCounted(c, cards);
    }

    /**
     * {@link #eraseDerived(Connection, java.util.Collection)}, with how many rows went by kind, for a certificate of destruction (S17 §5). The
     * kinds are named as a certificate may name them (never a word for text, content or a hash): {@code extractions}, {@code facts},
     * {@code chunks}, {@code llmCalls}, {@code answers} (Librarian answers emptied), {@code rippleRows}, {@code recordsRows}.
     */
    public static java.util.Map<String, Long> eraseDerivedCounted(Connection c, java.util.Collection<UUID> cards) throws SQLException {
        java.util.Map<String, Long> out = new java.util.TreeMap<>();
        if (cards.isEmpty()) {
            return out;
        }
        java.sql.Array ids = c.createArrayOf("uuid", cards.toArray());
        String[][] steps = {
                {"extractions", "DELETE FROM extractions WHERE card_id = ANY (?)"},
                {"facts", "DELETE FROM facts WHERE card_id = ANY (?)"},
                {"chunks", "SELECT count(*) FROM catalog_chunks WHERE card_id = ANY (?)"},
                {null, "SELECT chunks_erase(?)"},                                // and asks for the vacuum that takes the deleted rows off the disk pages
                {"llmCalls", "DELETE FROM llm_calls WHERE card_id = ANY (?)"},   // Tier 3's prompts and answers quote the passage (Sprint 10)
                {"answers", "SELECT librarian_forget(?)"},                       // the Librarian's sealed questions and answers that used it (Sprint 14)
                {"rippleRows", "SELECT ripple_forget(?)"},                       // its diffs, the tasks' references and notes, the notices (Sprint 16)
                {"recordsRows", "SELECT records_forget(?)"}};                    // its DSAR hits, disposition and workflow notes, S17 tasks (Sprint 17)
        for (String[] step : steps) {
            try (PreparedStatement ps = c.prepareStatement(step[1])) {
                ps.setArray(1, ids);
                if (step[1].startsWith("DELETE")) {
                    out.put(step[0], (long) ps.executeUpdate());
                } else {
                    try (ResultSet rs = ps.executeQuery()) {
                        if (step[0] != null && rs.next()) {
                            out.put(step[0], rs.getLong(1));
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * Refuses a shred whose change is not an approved key.shred, disposition or erasure covering this key with three different people
     * (S17 review L13). Read in the shredding transaction, after the key row is locked.
     */
    private static void authorised(Connection c, String keyId, String by, UUID changeId) throws SQLException {
        // a bare key.shred naming this key: proposer, approver and executor three different people
        boolean bare = !query(c, "SELECT 1 FROM admin_changes ch WHERE ch.change_id = ? AND ch.kind = 'key.shred' AND ch.state IN ('APPROVED','APPLIED') "
                + "AND ch.decided_by IS NOT NULL AND ch.payload ->> 'keyId' = ? AND three_people(ch.proposed_by, ch.decided_by, ?)", rs -> 1, changeId, keyId, by)
                .isEmpty();
        if (bare) {
            return;
        }
        // an approved disposition or erasure: every Edition under the key is covered by it, each with three different people
        boolean covered = !query(c, "WITH cards AS (SELECT card_id FROM catalog_cards WHERE key_id = ?), "
                + "items AS (SELECT d.card_id FROM disposition_items d WHERE d.change_id = ? AND d.state IN ('APPROVED','FAILED') AND d.decision = 'DESTROY' "
                + "  AND three_people(d.decided_by, d.approved_by, ?)), "
                + "erased AS (SELECT rc.card_id FROM erasure_requests r JOIN erasure_request_cards rc ON rc.request_id = r.request_id "
                + "  WHERE r.change_id = ? AND r.state = 'APPROVED' AND rc.state IN ('PENDING','FAILED') AND three_people(r.proposed_by, r.approved_by, ?)) "
                + "SELECT 1 WHERE EXISTS (SELECT 1 FROM cards) AND NOT EXISTS (SELECT 1 FROM cards k WHERE k.card_id NOT IN (SELECT card_id FROM items) "
                + "  AND k.card_id NOT IN (SELECT card_id FROM erased))", rs -> 1, keyId, changeId, by, changeId, by).isEmpty();
        if (!covered) {
            throw new KeyException(THREE_PEOPLE);
        }
    }

    @Override
    public void addRing(String ringId, String provider, String masterRef, CallNumber scope, String by) {
        count("INSERT INTO key_rings (ring_id, provider, master_ref, scope_path, created_by) VALUES (?, ?, ?, ?::ltree, ?)",
                ringId, provider, masterRef, scope.ltree(), by);
    }

    /**
     * Outside production, on first start: a key ring over the whole installation, so Editions can be encrypted from the first day. Does
     * nothing when any ring exists. Returns whether it made one.
     */
    public boolean seedInstallationRing(String ringId, String provider, String masterRef, String by) {
        return count("INSERT INTO key_rings (ring_id, provider, master_ref, scope_path, created_by) SELECT ?, ?, ?, ''::ltree, ? "
                + "WHERE NOT EXISTS (SELECT 1 FROM key_rings)", ringId, provider, masterRef, by) == 1;
    }

    /** What stops this node from using its rings' master keys (empty: all of them open here). */
    public List<String> masterKeyProblems() {
        List<String> out = new ArrayList<>();
        for (String ref : localRefs()) {
            try {
                masters.apply("LOCAL", ref);
            } catch (RuntimeException e) {
                out.add(e.getMessage());
            }
        }
        return out;
    }

    /** The LOCAL master key references of every ring, active or not (old Editions still open with them). */
    public List<String> localRefs() {
        return many("SELECT DISTINCT master_ref FROM key_rings WHERE provider = 'LOCAL' ORDER BY 1", rs -> rs.getString(1));
    }

    /** The fingerprints of LOCAL master keys, kept on their rings. */
    public static com.ash.suci.core.keys.KeyChecks checks(DataSource ds) {
        return new com.ash.suci.core.keys.KeyChecks() {
            @Override
            public java.util.Optional<String> expected(String ref) {
                try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                        "SELECT check_value FROM key_rings WHERE provider = 'LOCAL' AND master_ref = ? AND check_value IS NOT NULL LIMIT 1")) {
                    bind(ps, ref);
                    try (ResultSet rs = ps.executeQuery()) {
                        return rs.next() ? java.util.Optional.of(rs.getString(1)) : java.util.Optional.empty();
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException("key checks: " + e.getMessage(), e);
                }
            }

            @Override
            public String record(String ref, String checkValue) {
                try (Connection c = ds.getConnection()) {
                    try (PreparedStatement ps = c.prepareStatement("UPDATE key_rings SET check_value = ? WHERE provider = 'LOCAL' AND master_ref = ? "
                            + "AND check_value IS NULL AND NOT EXISTS (SELECT 1 FROM key_rings k WHERE k.provider = 'LOCAL' AND k.master_ref = ? "
                            + "AND k.check_value IS NOT NULL)")) {
                        bind(ps, checkValue, ref, ref);
                        ps.executeUpdate();
                    }
                    return expected(ref).orElse(checkValue);
                } catch (SQLException e) {
                    throw new IllegalStateException("key checks: " + e.getMessage(), e);
                }
            }
        };
    }

    /** The providers of the active rings (production warns about LOCAL ones). */
    public java.util.Set<String> activeProviders() {
        return new java.util.TreeSet<>(many("SELECT DISTINCT provider FROM key_rings WHERE active", rs -> rs.getString(1)));
    }

    interface Row<T> {
        T read(ResultSet rs) throws SQLException;
    }

    private static <T> List<T> query(Connection c, String sql, Row<T> row, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            List<T> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(row.read(rs));
                }
            }
            return out;
        }
    }

    private static int exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        }
    }

    private <T> Optional<T> one(String sql, Row<T> row, Object... args) {
        try (Connection c = ds.getConnection()) {
            return query(c, sql, row, args).stream().findFirst();
        } catch (SQLException e) {
            throw new KeyException("key storage failed: " + e.getMessage(), e);
        }
    }

    private <T> List<T> many(String sql, Row<T> row, Object... args) {
        try (Connection c = ds.getConnection()) {
            return query(c, sql, row, args);
        } catch (SQLException e) {
            throw new KeyException("key storage failed: " + e.getMessage(), e);
        }
    }

    private int count(String sql, Object... args) {
        try (Connection c = ds.getConnection()) {
            return exec(c, sql, args);
        } catch (SQLException e) {
            throw new KeyException("key storage failed: " + e.getMessage(), e);
        }
    }
}
