// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgDirectory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/**
 * What the leakage v10 worlds are built of, written straight into the catalogue as the Dock would have committed it (the Dock is not under
 * test in these probes; the {@code store} family publishes through it): Editions of one Volume with a title and one sentence as passages, one
 * fact each ({@code urn:concept:var}, the Test Strategy's VaR limit, in EUR), events, holds, Shelves and pins, recorded Librarian answers, and
 * many hidden documents quoting a figure in one batch.
 */
final class V10Bank {

    static final String VAR = "urn:concept:var", DESK = "urn:desk:fx", KEY = "sk-leakv10";
    private static final Pattern UUIDS = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern INSTANTS = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?(Z|[+-]\\d{2}:\\d{2})");

    private V10Bank() {
    }

    /**
     * Back-dates the seed's role history in transaction time to when each grant or revocation was valid, as if it had been recorded then: an
     * as-of read (S14's rule) asks what was known at the instant, and a seed writes every grant now. An open grant is known from its start; a
     * revocation from its end, the version it replaced known until then.
     */
    static void grantsRecordedWhenValid(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("UPDATE role_assignments x SET tx_from = x.valid_from, tx_to = COALESCE((SELECT min(y.valid_to) FROM role_assignments y WHERE "
                    + "y.principal_id = x.principal_id AND y.role_id = x.role_id AND y.scope_path = x.scope_path AND y.tx_to IS NULL AND y.valid_to IS NOT NULL), "
                    + "x.tx_to) "
                    + "WHERE x.tx_to IS NOT NULL");
            st.execute("UPDATE role_assignments SET tx_from = valid_to WHERE tx_to IS NULL AND valid_to IS NOT NULL");
            st.execute("UPDATE role_assignments SET tx_from = valid_from WHERE tx_to IS NULL AND valid_to IS NULL");
        }
    }

    /** The test signing key every Edition here names. */
    static void signingKey(Connection c, String node) throws SQLException {
        exec(c, "INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('" + KEY + "', '" + node
                + "', '\\x00', '\\x00', 'LOCAL') ON CONFLICT DO NOTHING");
    }

    static UUID node(Connection c, String call) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT node_id FROM library_nodes WHERE call_number = ?")) {
            ps.setString(1, call);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("no node " + call);
                }
                return rs.getObject(1, UUID.class);
            }
        }
    }

    static UUID node(DataSource ds, String call) throws SQLException {
        try (Connection c = ds.getConnection()) {
            return node(c, call);
        }
    }

    /** A committed Edition of the Volume, not yet published; {@code effectiveAt} may be null. */
    static UUID card(Connection c, String volume, int version, Instant effectiveAt) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                + "signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri, effective_at) SELECT node_id, ?, ?, repeat('a', 64), '\\x00', ?, "
                + "'{}', 'NONE', 'delta', 's', ?, ? FROM library_nodes WHERE call_number = ? RETURNING card_id")) {
            ps.setInt(1, version);
            ps.setString(2, "v=" + version + "," + volume);
            ps.setString(3, KEY);
            ps.setString(4, com.ash.suci.app.editions.EditionService.graphUri(volume + "@" + version));   // percent-encoded, as a publish names it
            ps.setTimestamp(5, effectiveAt == null ? null : Timestamp.from(effectiveAt));
            ps.setString(6, volume);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("no Volume " + volume);
                }
                return rs.getObject(1, UUID.class);
            }
        }
    }

    /** The card's passages, one per text, and its chunk state (every passage written). */
    static void passages(Connection c, UUID card, String... texts) throws SQLException {
        int at = 0;
        for (int i = 0; i < texts.length; i++) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_chunks (card_id, card_no, ordinal, kind, lang, heading, span_ref, words, chunk_sha256, "
                    + "chunker_version, content) SELECT card_id, card_no, ?, 'TEXT', 'en', '', ?, ?, ?, 'c1', ? FROM catalog_cards WHERE card_id = ?")) {
                ps.setInt(1, i);
                ps.setString(2, "char=" + at + "," + (at + texts[i].length()));
                ps.setInt(3, texts[i].split("\\s+").length);
                ps.setString(4, sha(texts[i]));
                ps.setString(5, texts[i]);
                ps.setObject(6, card);
                ps.executeUpdate();
            }
            at += texts[i].length() + 1;
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO chunk_state (card_id, version, passages) VALUES (?, 'c1', ?)")) {
            ps.setObject(1, card);
            ps.setInt(2, texts.length);
            ps.executeUpdate();
        }
    }

    /** A LIMIT fact; {@code subject} may be null (a quoting document's figure has none, so it matches any source's subject). */
    static void fact(Connection c, UUID card, int tier, int ordinal, String subject, String concept, String value, String currency, String extractor)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO facts (card_id, tier, ordinal, kind, subject_iri, concept_iri, op, value, value_text, currency, "
                + "span_ref, extractor) VALUES (?, ?, ?, 'LIMIT', ?, ?, '<=', ?::numeric, 'x', ?, 'char=0,1', ?)")) {
            ps.setObject(1, card);
            ps.setInt(2, tier);
            ps.setInt(3, ordinal);
            ps.setString(4, subject);
            ps.setString(5, concept);
            ps.setString(6, value);
            ps.setString(7, currency);
            ps.setString(8, extractor);
            ps.executeUpdate();
        }
    }

    static void event(Connection c, UUID card, String kind) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor, at) VALUES (?, ?, 'setup', clock_timestamp())")) {
            ps.setObject(1, card);
            ps.setString(2, kind);
            ps.executeUpdate();
        }
    }

    /** An event at a given instant (the as-of probes need an Edition published just before a grant begins). */
    static void eventAt(Connection c, UUID card, String kind, Instant at) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor, at) VALUES (?, ?, 'setup', ?)")) {
            ps.setObject(1, card);
            ps.setString(2, kind);
            ps.setTimestamp(3, Timestamp.from(at));
            ps.executeUpdate();
        }
    }

    /**
     * An Edition of the Volume with its title and one sentence as passages and one Tier 1 VaR fact of {@code value} EUR for {@code subject}
     * (null for a quoting document); published when asked.
     */
    static UUID edition(Connection c, String volume, int version, String title, String sentence, String subject, String value, boolean publish)
            throws SQLException {
        UUID card = card(c, volume, version, null);
        passages(c, card, title, sentence);
        fact(c, card, 1, 0, subject, VAR, value, "EUR", "t1");
        if (publish) {
            event(c, card, "PUBLISHED");
        }
        return card;
    }

    /** Puts a committed, never published Edition on the Hold Shelf (the SHACL gate held it). */
    static void hold(Connection c, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO hold_shelf (card_id, reason, report_sha256) VALUES (?, 'SHACL', repeat('f', 64))")) {
            ps.setObject(1, card);
            ps.executeUpdate();
        }
    }

    /**
     * {@code n} Volumes {@code <prefix><i>} under {@code stack}, each with a published Edition @1 quoting {@code value} EUR for VaR, written in
     * one transaction (one statement a row, so the catalogue's chain trigger sees each before the next). Returns how many were written.
     */
    static int quoters(DataSource ds, CallNumber stack, String prefix, int n, String value) throws SQLException {
        PgDirectory dir = new PgDirectory(ds);
        List<UUID> nodes = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            nodes.add(dir.add(stack.child("cn", prefix + i), NodeType.VOLUME, prefix + i).id());
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            List<UUID> cards = new ArrayList<>(n);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                    + "signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, 1, 'v=1,' || call_number, repeat('a', 64), "
                    + "'\\x00', ?, '{}', 'NONE', 'delta', 's', 'urn:dn:' || call_number || '@1' FROM library_nodes WHERE node_id = ? RETURNING card_id")) {
                for (UUID node : nodes) {
                    ps.setString(1, KEY);
                    ps.setObject(2, node);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        cards.add(rs.getObject(1, UUID.class));
                    }
                }
            }
            try (PreparedStatement f = c.prepareStatement("INSERT INTO facts (card_id, tier, ordinal, kind, subject_iri, concept_iri, op, value, value_text, "
                    + "currency, span_ref, extractor) VALUES (?, 1, 0, 'LIMIT', NULL, ?, '<=', ?::numeric, 'x', 'EUR', 'char=0,1', 't1')");
                    PreparedStatement e = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor) VALUES (?, 'PUBLISHED', 'setup')")) {
                int k = 0;
                for (UUID card : cards) {
                    f.setObject(1, card);
                    f.setString(2, VAR);
                    f.setString(3, value);
                    f.addBatch();
                    e.setObject(1, card);
                    e.addBatch();
                    if (++k % 500 == 0) {
                        f.executeBatch();
                        e.executeBatch();
                    }
                }
                f.executeBatch();
                e.executeBatch();
            }
            c.commit();
            return cards.size();
        }
    }

    /** A static Shelf homed at {@code home}, owned by {@code owner}, active now. */
    static UUID shelf(Connection c, String home, String owner) throws SQLException {
        UUID id;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelves (kind, home_node_id, owner, created_by) SELECT 'SHELF', node_id, ?, ? FROM library_nodes "
                + "WHERE call_number = ? RETURNING shelf_id")) {
            ps.setString(1, owner);
            ps.setString(2, owner);
            ps.setString(3, home);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                id = rs.getObject(1, UUID.class);
            }
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_versions (shelf_id, version, name, mode, state, active_from, created_by) "
                + "VALUES (?, 1, 'Limits', 'STATIC', 'ACTIVE', now(), ?)")) {
            ps.setObject(1, id);
            ps.setString(2, owner);
            ps.executeUpdate();
        }
        return id;
    }

    /** A Shelf member pinned to {@code card}. */
    static void pin(Connection c, UUID shelf, String volume, UUID card, String by) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_members (shelf_id, node_id, effect, pinned_card, added_by) SELECT ?, node_id, 'INCLUDE', ?, ? "
                + "FROM library_nodes WHERE call_number = ?")) {
            ps.setObject(1, shelf);
            ps.setObject(2, card);
            ps.setString(3, by);
            ps.setString(4, volume);
            ps.executeUpdate();
        }
    }

    /** A recorded Librarian answer of {@code principal}, at its own pair now, that used one passage of {@code card} (its ordinal and hash). */
    static UUID answer(Connection c, String principal, UUID shelf, UUID card, int ordinal, String sha) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, "
                + "question_mac, question_key_id, search_request, result) VALUES (?, ?, ?, ?, 1, now(), now(), repeat('e', 64), 'r/librarian-question/1', '{}', "
                + "'NO_SUPPORT')")) {
            ps.setObject(1, id);
            ps.setString(2, id.toString());
            ps.setString(3, principal);
            ps.setObject(4, shelf);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO librarian_answer_passages (answer_id, rank, card_id, ordinal, chunk_sha256, used) "
                + "VALUES (?, 1, ?, ?, ?, TRUE)")) {
            ps.setObject(1, id);
            ps.setObject(2, card);
            ps.setInt(3, ordinal);
            ps.setString(4, sha);
            ps.executeUpdate();
        }
        return id;
    }

    static String sha(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    static long count(DataSource ds, String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** Waits up to {@code seconds} for a count query to reach at least {@code least}; false when it never did. */
    static boolean await(DataSource ds, String countSql, long least, int seconds) throws Exception {
        long until = System.nanoTime() + seconds * 1_000_000_000L;
        while (count(ds, countSql) < least) {
            if (System.nanoTime() > until) {
                return false;
            }
            Thread.sleep(100);
        }
        return true;
    }

    /** An answer with every id and every instant replaced, so two answers that differ only by them compare byte for byte. */
    static String normalised(String text) {
        return INSTANTS.matcher(UUIDS.matcher(text).replaceAll("U")).replaceAll("T");
    }
}
