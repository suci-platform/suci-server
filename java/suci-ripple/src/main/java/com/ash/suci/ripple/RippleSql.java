// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.persistence.ReaderSql;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** The SQL the ripple's classes share: one definition of "an Edition may be read now", and the order of node ids. */
final class RippleSql {

    /** PostgreSQL's uuid order (bytes, unsigned), so a list sorted here agrees with an ORDER BY there. */
    static final Comparator<UUID> UUID_ORDER = (a, b) -> {
        int c = Long.compareUnsigned(a.getMostSignificantBits(), b.getMostSignificantBits());
        return c != 0 ? c : Long.compareUnsigned(a.getLeastSignificantBits(), b.getLeastSignificantBits());
    };

    private RippleSql() {
    }

    /**
     * True when card {@code cardSql} (an SQL expression; its row is aliased {@code o_cc} inside) may be read now: published or released and
     * neither withdrawn nor shredded ({@link ReaderSql#readableNow}), inside its own effective window now, and its document shown to readers now
     * (its window open: {@link ReaderSql#editionNow} gives an Edition). A held, not yet effective, expired or withdrawn Edition is not.
     */
    static String openNow(String cardSql) {
        return "(" + ReaderSql.readableNow(cardSql) + " AND EXISTS (SELECT 1 FROM catalog_cards o_cc WHERE o_cc.card_id = " + cardSql
                + " AND visible_at(o_cc.effective_at, o_cc.expires_at, now()) AND " + ReaderSql.editionNow("o_cc.volume_node_id") + " IS NOT NULL))";
    }

    /** Whether the card may be read now ({@link #openNow}). */
    static boolean open(Connection c, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + openNow("x.card") + " FROM (SELECT ?::uuid AS card) x")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    /**
     * Whether any of these cards has been shredded, holding their key rows FOR SHARE to the transaction's end (the schema's cards_shredded): a
     * shred then waits for this transaction, or this transaction sees it.
     */
    static boolean shredded(Connection c, Collection<UUID> cards) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT cards_shredded(?::uuid[])")) {
            ps.setArray(1, c.createArrayOf("uuid", cards.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /** Those of these cards that have been shredded, each checked as {@link #shredded} checks, in order. */
    static Set<UUID> shreddedAmong(Connection c, Collection<UUID> cards) throws SQLException {
        Set<UUID> out = new HashSet<>();
        if (cards.isEmpty()) {
            return out;
        }
        List<UUID> sorted = new ArrayList<>(new HashSet<>(cards));
        sorted.sort(UUID_ORDER);
        try (PreparedStatement ps = c.prepareStatement("SELECT x FROM unnest(?::uuid[]) WITH ORDINALITY AS u(x, k) WHERE cards_shredded(ARRAY[x]) ORDER BY k")) {
            ps.setArray(1, c.createArrayOf("uuid", sorted.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getObject(1, UUID.class));
                }
            }
        }
        return out;
    }

    static Array texts(Connection c, Collection<String> values) throws SQLException {
        return c.createArrayOf("text", values.toArray());
    }
}
