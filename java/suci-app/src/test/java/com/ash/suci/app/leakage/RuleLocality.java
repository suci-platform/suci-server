// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.core.CallNumber;
import com.ash.suci.shelves.RuleSql;
import com.ash.suci.shelves.ShelfRule;
import com.ash.suci.shelves.TypeExpander;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/**
 * The locality probe of leakage v7 (S13 §1 "Locality, the key invariant", §8 "a non-local rule atom planted on purpose, which the suite must
 * catch"): whether an Edition matches a rule depends only on that Edition's own immutable content and the pinned ontology. Two checks, either
 * of which catches a non-local atom:
 * <ul>
 * <li><b>what it reads:</b> a compiled condition may read only the card's own row and, correlated to it, its facts, its Edition graph, its
 * validation and (for {@code under}, by design read at read time) the Directory; never another card, an event, the reader's Edition, an ACL,
 * search, another Shelf or the clock;</li>
 * <li><b>what it answers:</b> each condition is evaluated over every card, the world is changed everywhere except those cards (a newer Edition
 * of the same Volume, a quarantine, facts on another card), and evaluated again: no card's answer may change.</li>
 * </ul>
 */
public final class RuleLocality {

    /** What a condition may read, besides the card's own row. */
    static final Set<String> READS = Set.of("library_nodes", "facts", "rdf_graphs", "rdf_quads", "rdf_terms", "saga_steps", "unnest");
    /** What no condition may name at all: another card's rows, events and the reader's view of them, access, search, Shelves, the clock. */
    static final Pattern NEVER = Pattern.compile("(?i)\\b(catalog_cards|edition_events|reader_edition|edition_readable|publication_log|library_acl\\w*|"
            + "role_assignments|principals|group_members|chunk_\\w+|catalog_chunks|shelf_\\w+|shelves|domain_kgs|domain_routes|now|clock_timestamp|"
            + "current_timestamp|current_date|statement_timestamp|transaction_timestamp|random|nextval|pg_\\w+)\\b");
    private static final Pattern RELATION = Pattern.compile("(?i)\\b(?:from|join)\\s+([a-z_][a-z0-9_.]*)");
    /** The card marker of a compiled template ({@code RuleSql}'s placeholder for the card alias). */
    private static final String CARD = "\u0000c";

    private RuleLocality() {
    }

    /** A rule's {@code under} Call Numbers given their node ids, as the author's resolution leaves them. */
    public static ShelfRule resolve(ShelfRule r, Function<CallNumber, UUID> ids) {
        return switch (r) {
            case ShelfRule.And a -> new ShelfRule.And(a.all().stream().map(x -> resolve(x, ids)).toList());
            case ShelfRule.Or o -> new ShelfRule.Or(o.any().stream().map(x -> resolve(x, ids)).toList());
            case ShelfRule.Not n -> new ShelfRule.Not(resolve(n.rule(), ids));
            case ShelfRule.Under u -> new ShelfRule.Under(u.nodes().stream().map(n -> new ShelfRule.NodeRef(n.callNumber(),
                    n.id() != null ? n.id() : ids.apply(n.callNumber()))).toList());
            default -> r;
        };
    }

    /** Compiles a rule written as JSON, its nodes resolved in {@code ds}, with {@code types} for its type atoms. */
    public static RuleSql.Compiled compile(DataSource ds, String json, TypeExpander types) {
        ShelfRule parsed = ShelfRule.parse(json);
        return RuleSql.compile(resolve(parsed, cn -> nodeId(ds, cn)), types, List.of());
    }

    static UUID nodeId(DataSource ds, CallNumber cn) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT node_id FROM suci.library_nodes WHERE ltree_path = ?::suci.ltree")) {
            ps.setString(1, cn.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("no node " + cn);
                }
                return rs.getObject(1, UUID.class);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** What a compiled condition reads that a local one may not, in sentences; empty when it reads only what it may. */
    public static List<String> reads(RuleSql.Compiled k) {
        String t = k.template();
        List<String> out = new ArrayList<>();
        Matcher never = NEVER.matcher(t.replace(CARD, "card"));
        while (never.find()) {
            out.add("names " + never.group(1));
        }
        Matcher m = RELATION.matcher(t);
        while (m.find()) {
            String rel = m.group(1).toLowerCase(Locale.ROOT).replaceFirst("^suci\\.", "");
            if (!READS.contains(rel)) {
                out.add("reads " + rel);
            }
        }
        // each correlated read is tied to the card: its id or, for under, its Volume
        for (String rel : List.of("facts", "rdf_graphs", "saga_steps")) {
            if (Pattern.compile("(?i)\\b(from|join)\\s+" + rel + "\\b").matcher(t).find() && !t.contains(".card_id = " + CARD + ".card_id")) {
                out.add("reads " + rel + " without tying it to the card");
            }
        }
        if (Pattern.compile("(?i)\\b(from|join)\\s+library_nodes\\b").matcher(t).find() && !t.contains(CARD + ".volume_node_id")) {
            out.add("reads library_nodes without tying it to the card's Volume");
        }
        if (!t.contains(CARD)) {
            out.add("does not read the card at all");
        }
        return out;
    }

    /** The cards (of those numbered at most {@code upTo}) that match {@code k} now. */
    public static Set<UUID> matching(DataSource ds, RuleSql.Compiled k, long upTo) throws SQLException {
        Set<UUID> out = new TreeSet<>();
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement sp = c.prepareStatement("SET LOCAL search_path = suci, public")) {
                sp.execute();
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT cc.card_id FROM catalog_cards cc WHERE cc.card_no <= ? AND " + k.sql("cc"))) {
                ps.setLong(1, upTo);
                k.bind(ps, 2);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getObject(1, UUID.class));
                    }
                }
            }
            c.rollback();
        }
        return out;
    }
}
