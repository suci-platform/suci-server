// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.IntFunction;
import javax.sql.DataSource;

/**
 * Catalogue cards for new Editions, and the lake commit coordinator (Sprint 3). A Library's Editions table in the lake has one writer at a
 * time in the whole cluster: {@link #commit} holds a PostgreSQL advisory lock for the Library while it numbers the Edition, writes it to
 * the lake and records its card, all in one transaction. So version numbers never collide, lake commits never race, and a card is only
 * ever recorded for a lake commit that happened. (A lake commit whose card then fails to record is an orphan: never shown, since readers
 * reach Editions only through cards.)
 */
public final class PgEditions {

    /** A Volume, and the Library whose lake table holds its Editions. */
    public record Volume(UUID nodeId, CallNumber callNumber, UUID libraryId) {
    }

    /** What a new Edition's card records; made by the publisher once it knows the version number. */
    public record NewCard(UUID cardId, String editionDn, Instant effectiveAt, Instant expiresAt, String sha256, byte[] signature, String signingKeyId,
            String signedManifest, String protection, String keyId, String lakeFormat, String lakeSnapshotRef, String classification,
            String editionGraphUri, String collectedMetaJson, String lakeProtection, Instant retainUntil, String lakeFilesJson) {

        /** Without write protection details (tests and tools): the audit trail only, no lake files recorded. */
        public NewCard(UUID cardId, String editionDn, Instant effectiveAt, Instant expiresAt, String sha256, byte[] signature, String signingKeyId,
                String signedManifest, String protection, String keyId, String lakeFormat, String lakeSnapshotRef, String classification,
                String editionGraphUri, String collectedMetaJson) {
            this(cardId, editionDn, effectiveAt, expiresAt, sha256, signature, signingKeyId, signedManifest, protection, keyId, lakeFormat,
                    lakeSnapshotRef, classification, editionGraphUri, collectedMetaJson, "AUDIT_TRAIL", null, "[]");
        }
    }

    /** A recorded card. */
    public record Card(UUID cardId, UUID volumeId, CallNumber volume, UUID libraryId, int version, String editionDn, Instant committedAt,
            Instant effectiveAt, Instant expiresAt, String sha256, byte[] signature, String signingKeyId, String signedManifest, String protection,
            String keyId, String lakeFormat, String lakeSnapshotRef, String classification, String editionGraphUri, String lakeProtection,
            Instant retainUntil, String lakeFilesJson, long chainSeq, String chainHash) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Card c && c.cardId.equals(cardId) && Arrays.equals(c.signature, signature);
        }

        @Override
        public int hashCode() {
            return cardId.hashCode();
        }
    }

    private static final String CARD = "SELECT c.card_id, c.volume_node_id, v.call_number, l.node_id, c.version_num, c.edition_dn, c.committed_at, "
            + "c.effective_at, c.expires_at, c.sha256, c.signature, c.signing_key_id, c.signed_manifest, c.protection, c.key_id, c.lake_format, "
            + "c.lake_snapshot_ref, c.classification, c.edition_graph_uri, c.lake_protection, c.retain_until, c.lake_files::text, c.chain_seq, c.chain_hash "
            + "FROM catalog_cards c JOIN library_nodes v ON v.node_id = c.volume_node_id "
            + "JOIN library_nodes l ON l.ltree_path = subpath(v.ltree_path, 0, 1) ";

    private final DataSource ds;

    public PgEditions(DataSource ds) {
        this.ds = ds;
    }

    /** The Volume at this Call Number (empty when there is none, or the node is not a Volume). */
    public Optional<Volume> volume(CallNumber at) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT v.node_id, l.node_id FROM library_nodes v JOIN library_nodes l "
                    + "ON l.ltree_path = subpath(v.ltree_path, 0, 1) WHERE v.call_number = ? AND v.node_type = 'VOLUME'")) {
                bind(ps, at.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(new Volume(rs.getObject(1, UUID.class), at, rs.getObject(2, UUID.class))) : Optional.empty();
                }
            }
        });
    }

    /**
     * Numbers, writes and records one Edition of {@code volume}, alone in the cluster for its Library: {@code make} receives the version
     * number, writes the Edition to the lake and returns its card. Anything {@code make} throws leaves no card.
     */
    public Card commit(Volume volume, IntFunction<NewCard> make) {
        return commit(volume, make, (c, card) -> {
        });
    }

    /** What else must be recorded with the card, in its transaction (the Dock's acquisition and first steps). */
    public interface AfterCard {
        void run(Connection c, NewCard card) throws SQLException;
    }

    /** As {@link #commit(Volume, IntFunction)}, with {@code after} run in the card's transaction: both are recorded, or neither. */
    public Card commit(Volume volume, IntFunction<NewCard> make, AfterCard after) {
        // first in line on this node, then in the cluster: at most one connection per Library per node waits for the cluster lock
        java.util.concurrent.locks.ReentrantLock local = LOCAL.computeIfAbsent(volume.libraryId(), k -> new java.util.concurrent.locks.ReentrantLock(true));
        local.lock();
        try {
            return commitLocked(volume, make, after);
        } finally {
            local.unlock();
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<UUID, java.util.concurrent.locks.ReentrantLock> LOCAL = new java.util.concurrent.ConcurrentHashMap<>();

    private Card commitLocked(Volume volume, IntFunction<NewCard> make, AfterCard after) {
        UUID id = tx(c -> {
            try (PreparedStatement lock = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended('suci-lake-editions:' || ?, 0))")) {
                bind(lock, volume.libraryId().toString());
                lock.execute();
            }
            int version;
            try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(MAX(version_num), 0) + 1 FROM catalog_cards WHERE volume_node_id = ?")) {
                bind(ps, volume.nodeId());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    version = rs.getInt(1);
                }
            }
            NewCard n = make.apply(version);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (card_id, volume_node_id, version_num, edition_dn, effective_at, expires_at, sha256, "
                    + "signature, signing_key_id, signed_manifest, protection, key_id, lake_format, lake_snapshot_ref, classification, edition_graph_uri, "
                    + "collected_meta, lake_protection, retain_until, lake_files) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?::jsonb) "
                    + "RETURNING card_id")) {
                bind(ps, n.cardId(), volume.nodeId(), version, n.editionDn(), ts(n.effectiveAt()), ts(n.expiresAt()), n.sha256(), n.signature(), n.signingKeyId(),
                        n.signedManifest(), n.protection(), n.keyId(), n.lakeFormat(), n.lakeSnapshotRef(), n.classification(), n.editionGraphUri(),
                        n.collectedMetaJson(), n.lakeProtection(), ts(n.retainUntil()), n.lakeFilesJson());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                }
            }
            after.run(c, n);
            return n.cardId();
        });
        return card(id).orElseThrow();
    }

    // ------------------------------------------------------------------------------------------------------------- group commit

    /**
     * One Edition waiting for its Library's next group commit. {@link #row} is called under the Library's lock with the Edition's version
     * (seal and sign there); {@link #card} after the lake took the whole group, with what the lake said.
     */
    public interface Grouped {
        /** About how many bytes the Edition's row holds (a group stays under {@link #GROUP_BYTES}). */
        long bytes();

        void row(int version);

        NewCard card(Object lake);
    }

    /** At most this many Editions, and about this many bytes, share one lake commit. */
    public static final int GROUP_EDITIONS = 200;
    public static final long GROUP_BYTES = 64L * 1024 * 1024;

    private record Waiting(Volume volume, Grouped g, AfterCard after, java.util.concurrent.CompletableFuture<Card> done) {
    }

    private static final java.util.concurrent.ConcurrentHashMap<UUID, java.util.concurrent.ConcurrentLinkedQueue<Waiting>> QUEUES =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * As {@link #commit(Volume, IntFunction, AfterCard)}, but Editions arriving together for one Library share one lake commit: the
     * first in line commits at once with whatever is waiting (alone, when it is quiet); those that arrive meanwhile go in the next
     * group. {@code lake} appends the group's rows (each {@link Grouped} as its caller made it) and returns what each card records.
     * Each Edition's card and {@code after} are kept under their own savepoint: one that fails (a duplicate key) fails alone.
     */
    public Card commitGrouped(Volume volume, Grouped g, AfterCard after, java.util.function.Function<List<Grouped>, Object> lake) {
        Waiting w = new Waiting(volume, g, after, new java.util.concurrent.CompletableFuture<>());
        QUEUES.computeIfAbsent(volume.libraryId(), k -> new java.util.concurrent.ConcurrentLinkedQueue<>()).add(w);
        java.util.concurrent.locks.ReentrantLock local = LOCAL.computeIfAbsent(volume.libraryId(), k -> new java.util.concurrent.locks.ReentrantLock(true));
        while (!w.done().isDone()) {                                    // a turn commits the next group, which may not yet hold ours
            local.lock();
            try {
                if (!w.done().isDone()) {
                    commitGroup(volume.libraryId(), lake);
                }
            } finally {
                local.unlock();
            }
        }
        try {
            return w.done().join();
        } catch (java.util.concurrent.CompletionException e) {
            if (e.getCause() instanceof RuntimeException r) {
                throw r;
            }
            throw new IllegalStateException(e.getCause());
        }
    }

    private void commitGroup(UUID libraryId, java.util.function.Function<List<Grouped>, Object> lake) {
        var queue = QUEUES.get(libraryId);
        List<Waiting> group = new ArrayList<>();
        long bytes = 0;
        for (Waiting next = queue.peek(); next != null && group.size() < GROUP_EDITIONS && (group.isEmpty() || bytes + next.g().bytes() <= GROUP_BYTES);
                next = queue.peek()) {
            group.add(queue.poll());
            bytes += next.g().bytes();
        }
        Map<Waiting, RuntimeException> failed = new java.util.LinkedHashMap<>();
        Map<Waiting, UUID> made = new java.util.LinkedHashMap<>();
        try {
            tx(c -> {
                try (PreparedStatement lock = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended('suci-lake-editions:' || ?, 0))")) {
                    bind(lock, libraryId.toString());
                    lock.execute();
                }
                Map<UUID, Integer> next = new java.util.HashMap<>();
                List<Waiting> sealed = new ArrayList<>();
                for (Waiting w : group) {
                    UUID vol = w.volume().nodeId();
                    if (!next.containsKey(vol)) {
                        try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(MAX(version_num), 0) + 1 FROM catalog_cards WHERE volume_node_id = ?")) {
                            bind(ps, vol);
                            try (ResultSet rs = ps.executeQuery()) {
                                rs.next();
                                next.put(vol, rs.getInt(1));
                            }
                        }
                    }
                    try {
                        w.g().row(next.get(vol));                       // sealed and signed as this version
                        next.merge(vol, 1, Integer::sum);
                        sealed.add(w);
                    } catch (RuntimeException e) {
                        failed.put(w, e);
                    }
                }
                if (sealed.isEmpty()) {
                    return null;
                }
                Object said = lake.apply(sealed.stream().map(Waiting::g).toList());   // one commit for the group; if it fails, all do
                for (Waiting w : sealed) {
                    java.sql.Savepoint sp = c.setSavepoint();
                    try {
                        NewCard n = w.g().card(said);
                        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (card_id, volume_node_id, version_num, edition_dn, effective_at, expires_at, sha256, "
                                + "signature, signing_key_id, signed_manifest, protection, key_id, lake_format, lake_snapshot_ref, classification, edition_graph_uri, "
                                + "collected_meta, lake_protection, retain_until, lake_files) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?::jsonb)")) {
                            bind(ps, n.cardId(), w.volume().nodeId(), versionOf(n.editionDn()), n.editionDn(), ts(n.effectiveAt()), ts(n.expiresAt()), n.sha256(),
                                    n.signature(), n.signingKeyId(), n.signedManifest(), n.protection(), n.keyId(), n.lakeFormat(), n.lakeSnapshotRef(),
                                    n.classification(), n.editionGraphUri(), n.collectedMetaJson(), n.lakeProtection(), ts(n.retainUntil()), n.lakeFilesJson());
                            ps.executeUpdate();
                        }
                        w.after().run(c, n);
                        c.releaseSavepoint(sp);
                        made.put(w, n.cardId());
                    } catch (SQLException | RuntimeException e) {
                        c.rollback(sp);
                        failed.put(w, e instanceof RuntimeException r ? r : new IllegalStateException("Edition catalogue failed: " + e.getMessage(), e));
                    }
                }
                return null;
            });
        } catch (RuntimeException e) {
            for (Waiting w : group) {
                if (!failed.containsKey(w)) {
                    w.done().completeExceptionally(e);                  // the group's transaction or its lake commit failed: so did each
                }
            }
            failed.forEach((w, x) -> w.done().completeExceptionally(x));
            return;
        }
        failed.forEach((w, x) -> w.done().completeExceptionally(x));
        made.forEach((w, id) -> w.done().complete(card(id).orElseThrow()));
    }

    private static int versionOf(String editionDn) {
        return Integer.parseInt(editionDn.substring(editionDn.lastIndexOf('@') + 1));
    }

    /** A card as its chain link covers it (the fields in the order catalog_card_link joins them). */
    public record Link(long seq, String hash, UUID cardId, String editionDn, String sha256, byte[] signature, String signingKeyId,
            String lakeSnapshotRef, String lakeProtection, String retainUntilMicros, String committedAtMicros, String lakeFilesJson, Instant retainUntil) {
    }

    /** A Library's chain, from {@code afterSeq} on, in order. */
    public List<Link> chain(UUID libraryId, long afterSeq, int limit) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT chain_seq, chain_hash, card_id, edition_dn, sha256, signature, signing_key_id, "
                    + "lake_snapshot_ref, lake_protection, COALESCE((extract(epoch FROM retain_until) * 1000000)::bigint::text, ''), "
                    + "(extract(epoch FROM committed_at) * 1000000)::bigint::text, lake_files::text, retain_until FROM catalog_cards "
                    + "WHERE chain_library = ? AND chain_seq > ? ORDER BY chain_seq LIMIT ?")) {
                bind(ps, libraryId, afterSeq, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Link> out = new ArrayList<>();
                    while (rs.next()) {
                        out.add(new Link(rs.getLong(1), rs.getString(2), rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5), rs.getBytes(6),
                                rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11), rs.getString(12),
                                instant(rs.getTimestamp(13))));
                    }
                    return out;
                }
            }
        });
    }

    /** The Library a node is in (its root), if the node exists. */
    public Optional<UUID> libraryOf(CallNumber at) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT l.node_id FROM library_nodes n JOIN library_nodes l ON l.ltree_path = subpath(n.ltree_path, 0, 1) "
                    + "WHERE n.call_number = ?")) {
                bind(ps, at.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(rs.getObject(1, UUID.class)) : Optional.empty();
                }
            }
        });
    }

    public Optional<Card> card(UUID cardId) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement(CARD + "WHERE c.card_id = ?")) {
                bind(ps, cardId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(card(rs)) : Optional.empty();
                }
            }
        });
    }

    /** A Volume's cards, newest first. */
    public List<Card> cards(UUID volumeId) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement(CARD + "WHERE c.volume_node_id = ? ORDER BY c.version_num DESC")) {
                bind(ps, volumeId);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Card> out = new java.util.ArrayList<>();
                    while (rs.next()) {
                        out.add(card(rs));
                    }
                    return out;
                }
            }
        });
    }

    /** Whether a reader sees this Edition now: it is the one in effect for its document (not yet in effect, expired or replaced: no). */
    public boolean readerSees(UUID cardId) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT " + ReaderSql.editionNow("volume_node_id") + " = card_id FROM catalog_cards WHERE card_id = ?")) {
                bind(ps, cardId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() && rs.getBoolean(1);
                }
            }
        });
    }

    /**
     * The Edition a reader sees of a document as of (validAt, knownAt) by the Time Machine's rule (S14 §5, {@link ReaderSql#editionAsOf}): the
     * one the rule gave then, still readable now; empty when there is none.
     */
    public Optional<UUID> readerEditionAt(UUID volumeId, Instant validAt, Instant knownAt) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT " + ReaderSql.editionAsOf("?::uuid", validAt, knownAt))) {
                bind(ps, volumeId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.ofNullable(rs.getObject(1, UUID.class)) : Optional.<UUID>empty();
                }
            }
        });
    }

    /** Publishes this node's public signing keys (once; a key id is fixed by its keys, so a second publish changes nothing). */
    public void publishSigningKey(String keyId, String nodeId, byte[] mlDsaPublic, byte[] ed25519Public, String provider) {
        tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) "
                    + "VALUES (?, ?, ?, ?, ?) ON CONFLICT (key_id) DO NOTHING")) {
                bind(ps, keyId, nodeId, mlDsaPublic, ed25519Public, provider);
                ps.executeUpdate();
            }
            return null;
        });
    }

    /** A signing key's public halves and the node that holds it. */
    public record SigningKeyRow(String keyId, String nodeId, byte[] mlDsa, byte[] ed25519, String provider, Instant retiredAt) {
    }

    public Optional<SigningKeyRow> signingKey(String keyId) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT key_id, node_id, ml_dsa_public, ed25519_public, provider, retired_at FROM signing_keys "
                    + "WHERE key_id = ?")) {
                bind(ps, keyId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(new SigningKeyRow(rs.getString(1), rs.getString(2), rs.getBytes(3), rs.getBytes(4), rs.getString(5),
                            instant(rs.getTimestamp(6)))) : Optional.empty();
                }
            }
        });
    }

    private static Card card(ResultSet rs) throws SQLException {
        return new Card(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), CallNumber.parse(rs.getString(3)), rs.getObject(4, UUID.class),
                rs.getInt(5), rs.getString(6), instant(rs.getTimestamp(7)), instant(rs.getTimestamp(8)), instant(rs.getTimestamp(9)), rs.getString(10),
                rs.getBytes(11), rs.getString(12), rs.getString(13), rs.getString(14), rs.getString(15), rs.getString(16), rs.getString(17),
                rs.getString(18), rs.getString(19), rs.getString(20), instant(rs.getTimestamp(21)), rs.getString(22), rs.getLong(23), rs.getString(24));
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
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
            throw new IllegalStateException("Edition catalogue failed: " + e.getMessage(), e);
        }
    }
}
