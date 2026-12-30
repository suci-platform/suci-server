// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import com.ash.suci.persistence.ReaderSql;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Which pair of Editions a publication asks for (S16 §1: "(previous, new)"), in one place for the diff's follower and the ripple, so both
 * name the same pair.
 *
 * <ul>
 * <li>The previous Edition of a card is the newest lower version of its Volume that a reader may still read now (published or released,
 * not quarantined, not shredded): a pair against an Edition nobody can name helps nobody, and a shredded one is never compared.</li>
 * <li>A PUBLISHED or RELEASED card asks for (previous, card) when it has a previous one.</li>
 * <li>A RELEASED card (an older Edition back from quarantine) may now be the previous Edition of the next readable one, so it also asks for
 * (card, next) when it is.</li>
 * </ul>
 * Stateless; it reads in the caller's transaction.
 */
public final class DiffPairs {

    /** An ordered pair of one Volume's Editions, the earlier first. */
    public record Pair(UUID volume, UUID earlier, UUID later) {
    }

    private DiffPairs() {
    }

    /** The newest lower Edition of the card's Volume that is readable now, if any. */
    public static Optional<Pair> previous(Connection c, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT n.volume_node_id, (SELECT p.card_id FROM catalog_cards p WHERE p.volume_node_id = n.volume_node_id "
                + "AND p.version_num < n.version_num AND " + ReaderSql.readableNow("p.card_id") + " ORDER BY p.version_num DESC LIMIT 1) "
                + "FROM catalog_cards n WHERE n.card_id = ?")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || rs.getObject(2) == null) {
                    return Optional.empty();
                }
                return Optional.of(new Pair(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), card));
            }
        }
    }

    /** The lowest higher Edition of the card's Volume that is readable now, if any. */
    static Optional<UUID> next(Connection c, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT x.card_id FROM catalog_cards n JOIN catalog_cards x ON x.volume_node_id = n.volume_node_id "
                + "AND x.version_num > n.version_num WHERE n.card_id = ? AND " + ReaderSql.readableNow("x.card_id") + " ORDER BY x.version_num LIMIT 1")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getObject(1, UUID.class)) : Optional.empty();
            }
        }
    }

    /** The pairs one publication log row asks for: none for any kind but PUBLISHED and RELEASED. */
    public static List<Pair> forRow(Connection c, String kind, UUID card) throws SQLException {
        List<Pair> out = new ArrayList<>();
        if (card == null || !("PUBLISHED".equals(kind) || "RELEASED".equals(kind))) {
            return out;
        }
        previous(c, card).ifPresent(out::add);
        if ("RELEASED".equals(kind)) {
            Optional<UUID> next = next(c, card);
            if (next.isPresent()) {
                Optional<Pair> back = previous(c, next.get());
                if (back.isPresent() && back.get().earlier().equals(card)) {
                    out.add(back.get());
                }
            }
        }
        return out;
    }
}
