// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Finding Editions in the catalogue (the first {@code search_catalog}, F-MCP-01): every word of the query must appear in the Volume's
 * name or Call Number, or in what extraction found in the Edition (front matter, identifiers, terms, amounts, table cells). Only the
 * Edition a reader sees now is found in each Volume. Ranked by how many places match, then newest first. Who may see each hit is decided
 * by the caller. Full-text and semantic search come with the index (Sprint 11).
 */
public final class PgCatalogSearch {

    public record Match(String kind, String label, String valueJson, String spanRef) {
    }

    public record Hit(UUID cardId, CallNumber volume, String volumeName, String editionDn, int version, Instant committedAt, String classification,
            String title, int score, List<Match> matches) {
    }

    private final DataSource ds;

    public PgCatalogSearch(DataSource ds) {
        this.ds = ds;
    }

    /** The words searched: up to eight, two characters or more, lower case. */
    public static List<String> words(String query) {
        List<String> out = new ArrayList<>();
        for (String w : (query == null ? "" : query).toLowerCase(Locale.ROOT).split("[\\s,;]+")) {
            String t = w.strip();
            if (t.length() >= 2 && !out.contains(t) && out.size() < 8) {
                out.add(t);
            }
        }
        return out;
    }

    /** Up to {@code limit} candidates under {@code under} (null: everywhere). */
    public List<Hit> search(String query, CallNumber under, int limit) {
        List<String> words = words(query);
        if (words.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("SELECT c.card_id, v.call_number, v.display_name, c.edition_dn, c.version_num, c.committed_at, c.classification, "
                + "(SELECT e.value #>> '{}' FROM extractions e WHERE e.card_id = c.card_id AND e.kind = 'FRONTMATTER' AND e.label = 'title' LIMIT 1), (0");
        List<Object> args = new ArrayList<>();
        for (String w : words) {
            sql.append(" + (SELECT count(*) FROM extractions e WHERE e.card_id = c.card_id AND (lower(e.value::text) LIKE ? OR lower(e.label) LIKE ?))"
                    + " + CASE WHEN lower(v.display_name) LIKE ? THEN 3 ELSE 0 END");
            String like = like(w);
            args.add(like);
            args.add(like);
            args.add(like);
        }
        sql.append(") AS score FROM library_nodes v JOIN catalog_cards c ON c.card_id = " + ReaderSql.editionNow("v.node_id") + " WHERE v.node_type = 'VOLUME'");
        if (under != null) {
            sql.append(" AND v.ltree_path <@ ?::ltree");
            args.add(under.ltree());
        }
        for (String w : words) {
            sql.append(" AND (lower(v.call_number) LIKE ? OR lower(v.display_name) LIKE ? OR EXISTS (SELECT 1 FROM extractions e WHERE e.card_id = c.card_id "
                    + "AND (lower(e.value::text) LIKE ? OR lower(e.label) LIKE ?)))");
            String like = like(w);
            args.add(like);
            args.add(like);
            args.add(like);
            args.add(like);
        }
        sql.append(" ORDER BY score DESC, c.committed_at DESC LIMIT ?");
        args.add(limit);
        try (Connection c = ds.getConnection()) {
            Map<UUID, Hit> hits = new LinkedHashMap<>();
            try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                bind(ps, args.toArray());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        UUID id = rs.getObject(1, UUID.class);
                        hits.put(id, new Hit(id, CallNumber.parse(rs.getString(2)), rs.getString(3), rs.getString(4), rs.getInt(5),
                                rs.getTimestamp(6).toInstant(), rs.getString(7), rs.getString(8), rs.getInt(9), new ArrayList<>()));
                    }
                }
            }
            for (Hit h : hits.values()) {
                StringBuilder m = new StringBuilder("SELECT kind, label, value::text, span_ref FROM extractions WHERE card_id = ? AND (false");
                List<Object> margs = new ArrayList<>();
                margs.add(h.cardId());
                for (String w : words) {
                    m.append(" OR lower(value::text) LIKE ? OR lower(label) LIKE ?");
                    margs.add(like(w));
                    margs.add(like(w));
                }
                m.append(") ORDER BY tier, ordinal LIMIT 5");
                try (PreparedStatement ps = c.prepareStatement(m.toString())) {
                    bind(ps, margs.toArray());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            h.matches().add(new Match(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)));
                        }
                    }
                }
            }
            return new ArrayList<>(hits.values());
        } catch (SQLException e) {
            throw new IllegalStateException("catalogue search failed: " + e.getMessage(), e);
        }
    }

    /** The card of an Edition by its name ({@code <Volume>@<n>}). */
    public java.util.Optional<UUID> cardNamed(String editionDn) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT card_id FROM catalog_cards WHERE edition_dn = ?")) {
            bind(ps, editionDn);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? java.util.Optional.of(rs.getObject(1, UUID.class)) : java.util.Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("catalogue lookup failed: " + e.getMessage(), e);
        }
    }

    private static String like(String w) {
        return "%" + w.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }
}
