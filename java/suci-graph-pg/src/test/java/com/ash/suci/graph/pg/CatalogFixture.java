// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgDirectory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;

/**
 * Directory nodes, catalog cards and Edition events for graph tests, and an independent model of which Edition a reader sees (the rule of
 * {@code reader_edition}, written again in Java so the provider's scope is checked against something it does not share).
 */
final class CatalogFixture {

    record Event(String kind, Instant at) {
    }

    static final class Card {
        final String cardId;
        final String volume;          // node id
        final int version;
        final Instant committed;
        final Instant effective;
        final Instant expires;
        final String graphIri;
        final List<Event> events = new ArrayList<>();

        Card(String cardId, String volume, int version, Instant committed, Instant effective, Instant expires, String graphIri) {
            this.cardId = cardId;
            this.volume = volume;
            this.version = version;
            this.committed = committed;
            this.effective = effective;
            this.expires = expires;
            this.graphIri = graphIri;
        }
    }

    private final DataSource ds;
    private final PgDirectory dir;
    final List<Card> cards = new ArrayList<>();

    CatalogFixture(DataSource ds) throws SQLException {
        this.ds = ds;
        this.dir = new PgDirectory(ds);
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-graph', 'test', '\\x00', '\\x00', "
                    + "'LOCAL') ON CONFLICT DO NOTHING");
        }
    }

    String node(CallNumber cn, NodeType type) throws SQLException {
        dir.add(cn, type, cn.rdns().getFirst().value());
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT node_id::text FROM library_nodes WHERE ltree_path = ?::ltree")) {
            ps.setString(1, cn.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    Card card(String volume, int version, Instant committed, Instant effective, Instant expires) throws SQLException {
        String iri = "urn:dn:test:" + volume + "@" + version;
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, "
                + "edition_dn, committed_at, effective_at, expires_at, sha256, signature, signing_key_id, signed_manifest, protection, lake_format, "
                + "lake_snapshot_ref, edition_graph_uri) VALUES (?::uuid, ?, ?, ?, ?, ?, repeat('a', 64), '\\x00', 'sk-graph', '{}', 'NONE', 'delta', "
                + "'s', ?) RETURNING card_id::text")) {
            ps.setString(1, volume);
            ps.setInt(2, version);
            ps.setString(3, "v=" + version + "," + volume);
            ps.setTimestamp(4, Timestamp.from(committed));
            ps.setTimestamp(5, effective == null ? null : Timestamp.from(effective));
            ps.setTimestamp(6, expires == null ? null : Timestamp.from(expires));
            ps.setString(7, iri);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                Card card = new Card(rs.getString(1), volume, version, committed, effective, expires, iri);
                cards.add(card);
                return card;
            }
        }
    }

    void event(Card card, String kind, Instant at) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor, at) "
                + "VALUES (?::uuid, ?, 'test', ?)")) {
            ps.setString(1, card.cardId);
            ps.setString(2, kind);
            ps.setTimestamp(3, Timestamp.from(at));
            ps.executeUpdate();
        }
        card.events.add(new Event(kind, at));
    }

    // ---------------------------------------------------------------------------------------------------------------- the model

    static boolean readable(Card card, Instant known) {
        boolean shown = card.events.stream().anyMatch(e -> (e.kind.equals("PUBLISHED") || e.kind.equals("RELEASED")) && !e.at.isAfter(known));
        boolean hidden = card.events.stream().anyMatch(e -> !e.at.isAfter(known) && (e.kind.equals("SHREDDED") || e.kind.equals("QUARANTINED")
                && card.events.stream().noneMatch(r -> r.kind.equals("RELEASED") && r.at.isAfter(e.at) && !r.at.isAfter(known))));
        return shown && !hidden;
    }

    /**
     * The card a reader sees of a volume at {@code at} as known at {@code known}, or null: the schema's rule then, kept only while that card is
     * still readable now (S14 §5, the Time Machine: a quarantine or shred since hides it at every instant, never bringing back the one before).
     */
    Card readerEdition(String volume, Instant at, Instant known) {
        Card then = ruleThen(volume, at, known);
        return then != null && readable(then, Instant.now()) ? then : null;
    }

    /** The schema's {@code reader_edition} alone: the card a reader saw of a volume at {@code at} as known at {@code known}, or null. */
    Card ruleThen(String volume, Instant at, Instant known) {
        Card newest = null;
        for (Card c : cards) {
            if (c.volume.equals(volume) && !c.committed.isAfter(known) && (c.effective == null || !c.effective.isAfter(at)) && readable(c, known)
                    && (newest == null || c.version > newest.version)) {
                newest = c;
            }
        }
        if (newest == null) {
            return null;
        }
        boolean visible = (newest.effective == null || !newest.effective.isAfter(at)) && (newest.expires == null || newest.expires.isAfter(at));
        return visible ? newest : null;
    }

    /** True when ltree path {@code p} is {@code under} or below it. */
    static boolean under(String p, String under) {
        return p.equals(under) || p.startsWith(under + ".");
    }
}
