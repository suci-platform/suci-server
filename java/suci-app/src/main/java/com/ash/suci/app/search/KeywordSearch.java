// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.PgChunks;
import com.ash.suci.persistence.ReaderSql;
import com.ash.suci.query.lexical.Analyzer;
import com.ash.suci.query.lexical.Bm25;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Search by words, by meaning and by concept in one reader's scope (Sprint 11), on any PostgreSQL. Which passages are ranked, and how, depends only on passages in the scope:
 * the scope is in the statement that finds them, and the weights are frozen ({@link Bm25}). What is found is only a proposal: {@link #confirm}
 * reads the passages themselves in one statement that applies the scope and the publication rule again, and only that is shown.
 */
final class KeywordSearch {

    /** At most this many passages are ranked. Past it the query's rarest terms choose which, and the answer says it was cut. */
    static final int MOST = 5_000;
    /** An as-of search asks the publication rule of every document in scope. */
    static final int MOST_VOLUMES_AS_OF = 50_000;

    /** What to search: {@code validAt} and {@code knownAt} both null for now. */
    record Scope(SubtreeScope nodes, Instant validAt, Instant knownAt) {
        boolean now() {
            return validAt == null;
        }
    }

    /** @param cut more passages matched than were ranked */
    record Ranked(List<Bm25.Hit> hits, boolean cut) {
    }

    /** A passage the reader may see, with its Edition. */
    record Passage(long chunkId, UUID cardId, String edition, CallNumber volume, String volumeName, int version, String title, String classification,
            Instant committedAt, String protection, String keyId, int ordinal, String kind, String lang, String heading, String span, String sha256, String content,
            byte[] sealed) {
    }

    private KeywordSearch() {
    }

    /**
     * The passages of every language, ranked together: the query is read as each language would ({@code terms} by {@link Analyzer#group}), and
     * finds the passages of that language only, by that language's statistics.
     */
    static Ranked rank(Connection c, Scope scope, Map<String, ? extends Collection<String>> terms, Function<String, Bm25.Statistics> stats) throws SQLException {
        List<Bm25.Hit> all = new ArrayList<>();
        boolean cut = false;
        for (String lang : new TreeSet<>(terms.keySet())) {
            Ranked r = rank(c, scope, lang, terms.get(lang), stats.apply(lang));
            all.addAll(r.hits());
            cut |= r.cut();
        }
        all.sort(Bm25.BEST_FIRST);
        return new Ranked(all, cut);
    }

    private static Ranked rank(Connection c, Scope scope, String lang, Collection<String> terms, Bm25.Statistics stats) throws SQLException {
        if (terms.isEmpty() || scope.nodes().allowed().isEmpty()) {
            return new Ranked(List.of(), false);
        }
        List<String> query = terms.stream().distinct()
                .sorted(Comparator.<String>comparingDouble(t -> -stats.idf().getOrDefault(t, stats.highestIdf())).thenComparing(Comparator.naturalOrder())).toList();
        Map<Long, Bm25.Passage> found = new LinkedHashMap<>();
        propose(c, scope, lang, query, query, MOST + 1, found);
        boolean cut = found.size() > MOST;
        if (cut) {
            found.clear();
            for (String t : query) {                                 // the rarest first; within a term, a fixed order
                if (found.size() < MOST) {
                    propose(c, scope, lang, List.of(t), query, MOST - found.size(), found);
                }
            }
        }
        return new Ranked(Bm25.rank(query, found.values(), stats, found.size()), cut);
    }

    private static void propose(Connection c, Scope scope, String lang, List<String> any, List<String> query, int most, Map<Long, Bm25.Passage> found) throws SQLException {
        List<Object> args = new ArrayList<>();
        String from = scope.now()
                ? "chunk_index i JOIN library_nodes n ON n.node_id = i.volume_node_id WHERE (i.window_to IS NULL OR i.window_to > now())"
                : "library_nodes n JOIN catalog_cards cc ON cc.card_id = " + ReaderSql.editionOf("n.node_id", ReaderSql.ts(scope.validAt()), ReaderSql.ts(scope.knownAt()))
                        + " JOIN catalog_chunks i ON i.card_id = cc.card_id WHERE n.node_type = 'VOLUME'";
        String sql = "SELECT i.chunk_id, i.lex_length, (SELECT string_agg(u.lexeme || ' ' || cardinality(u.positions), ' ') FROM unnest(i.lex) u "
                + "WHERE u.lexeme = ANY(?)) FROM " + from + (lang.equals(Analyzer.OTHER) ? " AND NOT i.lang = ANY(?)" : " AND i.lang = ANY(?)") + " AND i.lex @@ ?::tsquery AND " + in(scope.nodes(), args) + " AND NOT i.chunk_id = ANY(?) "
                + "ORDER BY i.chunk_id LIMIT ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int p = 1;
            ps.setArray(p++, c.createArrayOf("text", query.toArray()));
            ps.setArray(p++, c.createArrayOf("text", lang.equals(Analyzer.OTHER) ? Analyzer.LANGUAGES.toArray() : new Object[] {lang}));
            ps.setString(p++, any.stream().map(PgChunks::quoted).collect(Collectors.joining(" | ")));
            for (Object a : args) {
                ps.setObject(p++, a);
            }
            ps.setArray(p++, c.createArrayOf("bigint", found.keySet().toArray()));
            ps.setInt(p, most);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Integer> counts = new HashMap<>();
                    String[] f = rs.getString(3).split(" ");
                    for (int i = 0; i < f.length; i += 2) {
                        counts.put(f[i], Integer.parseInt(f[i + 1]));
                    }
                    found.put(rs.getLong(1), new Bm25.Passage(rs.getLong(1), rs.getInt(2), counts));
                }
            }
        }
    }

    /** In a scope of up to this many passages every distance is computed; past it the index chooses which. */
    static final int MOST_EXACT = 200_000;
    static final int NEAREST = 100;

    /**
     * The passages in scope whose vectors are nearest to the query's, nearest first. How they are looked for is decided by the scope's own size
     * alone, never by what is outside it.
     */
    static List<Long> nearest(Connection c, Scope scope, String vector, String model) throws SQLException {
        return nearest(c, scope, vector, model, MOST_EXACT);
    }

    static List<Long> nearest(Connection c, Scope scope, String vector, String model, int mostExact) throws SQLException {
        List<Object> args = new ArrayList<>();
        String in = in(scope.nodes(), args);
        String now = "FROM chunk_index i JOIN library_nodes n ON n.node_id = i.volume_node_id WHERE (i.window_to IS NULL OR i.window_to > now()) AND i.model_id = ? AND " + in;
        String from = scope.now() ? now
                : "FROM library_nodes n JOIN catalog_cards cc ON cc.card_id = " + ReaderSql.editionOf("n.node_id", ReaderSql.ts(scope.validAt()), ReaderSql.ts(scope.knownAt()))
                        + " JOIN catalog_chunks k ON k.card_id = cc.card_id JOIN chunk_vectors i ON i.chunk_id = k.chunk_id WHERE n.node_type = 'VOLUME' AND i.model_id = ? AND " + in;
        boolean exact = !scope.now() || count(c, "SELECT count(*) FROM (SELECT 1 " + now + " LIMIT " + (mostExact + 1) + ") x", model, args) <= mostExact;
        String sql;
        if (exact) {
            // the + 0 keeps the planner off the approximate index, which could miss passages in a narrow scope
            sql = "SELECT i.chunk_id " + from + " ORDER BY (i.embedding <#> ?::halfvec) + 0, i.chunk_id LIMIT " + NEAREST;
        } else {
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL hnsw.ef_search = 100; SET LOCAL hnsw.iterative_scan = 'relaxed_order'; SET LOCAL hnsw.max_scan_tuples = 20000");
            }
            sql = "SELECT chunk_id FROM (SELECT i.chunk_id, i.embedding <#> ?::halfvec AS far " + from + " ORDER BY far LIMIT " + NEAREST + ") x ORDER BY far + 0, chunk_id";
        }
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int p = 1;
            if (!exact) {
                ps.setString(p++, vector);
            }
            ps.setString(p++, model);
            for (Object a : args) {
                ps.setObject(p++, a);
            }
            if (exact) {
                ps.setString(p, vector);
            }
            List<Long> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getLong(1));
                }
            }
            return out;
        }
    }

    /**
     * The passages in scope that name one of the concepts, whatever words they use for it: those that name an asked one first, then by how
     * often. Terms are read as recorded by {@code knownAt}.
     */
    static List<Long> about(Connection c, Scope scope, Collection<String> asked, Collection<String> near) throws SQLException {
        List<Object> args = new ArrayList<>();
        String in = in(scope.nodes(), args);
        String from = scope.now()
                ? "FROM chunk_index i JOIN library_nodes n ON n.node_id = i.volume_node_id JOIN catalog_chunks k ON k.chunk_id = i.chunk_id"
                : "FROM library_nodes n JOIN catalog_cards cc ON cc.card_id = " + ReaderSql.editionOf("n.node_id", ReaderSql.ts(scope.validAt()), ReaderSql.ts(scope.knownAt()))
                        + " JOIN catalog_chunks k ON k.card_id = cc.card_id";
        String at = "split_part(substr(%s.span_ref, 6), ',', %d)::int";
        String sql = "SELECT k.chunk_id " + from + " JOIN extractions e ON e.card_id = k.card_id AND e.tier = 1 AND e.kind = 'TERM' AND e.label = ANY (?) AND "
                + at.formatted("e", 1) + " >= " + at.formatted("k", 1) + " AND " + at.formatted("e", 1) + " < " + at.formatted("k", 2)
                + (scope.now() ? " WHERE (i.window_to IS NULL OR i.window_to > now()) AND " : " AND e.recorded_at <= " + ReaderSql.ts(scope.knownAt()) + " WHERE n.node_type = 'VOLUME' AND ") + in
                + " GROUP BY k.chunk_id ORDER BY bool_or(e.label = ANY (?)) DESC, count(*) DESC, k.chunk_id LIMIT " + NEAREST;
        List<String> all = new ArrayList<>(asked);
        all.addAll(near);
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int p = 1;
            ps.setArray(p++, c.createArrayOf("text", all.toArray()));
            for (Object a : args) {
                ps.setObject(p++, a);
            }
            ps.setArray(p, c.createArrayOf("text", asked.toArray()));
            List<Long> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getLong(1));
                }
            }
            return out;
        }
    }

    private static int count(Connection c, String sql, String model, List<Object> args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, model);
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 2, args.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** Those of {@code chunks} the reader may see, read in the statement that decides it (the leak boundary). */
    static Map<Long, Passage> confirm(Connection c, Scope scope, List<Long> chunks) throws SQLException {
        List<Object> args = new ArrayList<>();
        String sql = "SELECT k.chunk_id, cc.card_id, cc.edition_dn, n.call_number, n.display_name, cc.version_num, (SELECT e.value #>> '{}' FROM extractions e "
                + "WHERE e.card_id = cc.card_id AND e.kind = 'FRONTMATTER' AND e.label = 'title' LIMIT 1), cc.classification, cc.committed_at, cc.protection, "
                + "cc.key_id, k.ordinal, k.kind, k.lang, k.heading, k.span_ref, k.chunk_sha256, k.content, k.content_enc FROM catalog_chunks k "
                + "JOIN catalog_cards cc ON cc.card_id = k.card_id JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE " + in(scope.nodes(), args)
                + " AND k.chunk_id = ANY(?) AND NOT search_is_off(n.node_id) AND "
                + (scope.now() ? ReaderSql.publishedNow("cc") : ReaderSql.published("cc", scope.validAt(), scope.knownAt()));
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int p = 1;
            for (Object a : args) {
                ps.setObject(p++, a);
            }
            ps.setArray(p, c.createArrayOf("bigint", chunks.toArray()));
            Map<Long, Passage> out = new HashMap<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getLong(1), new Passage(rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3), CallNumber.parse(rs.getString(4)),
                            rs.getString(5), rs.getInt(6), rs.getString(7), rs.getString(8), rs.getTimestamp(9).toInstant(), rs.getString(10), rs.getString(11),
                            rs.getInt(12), rs.getString(13), rs.getString(14), rs.getString(15), rs.getString(16), rs.getString(17), rs.getString(18), rs.getBytes(19)));
                }
            }
            return out;
        }
    }

    /** Whether the scope holds more documents than an as-of search may ask about. */
    static boolean tooWideAsOf(Connection c, Scope scope) throws SQLException {
        List<Object> args = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM (SELECT 1 FROM library_nodes n WHERE n.node_type = 'VOLUME' AND "
                + in(scope.nodes(), args) + " LIMIT " + (MOST_VOLUMES_AS_OF + 1) + ") x")) {
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1) > MOST_VOLUMES_AS_OF;
            }
        }
    }

    /** The node {@code n} is under an allowed subtree and under no denied one. */
    private static String in(SubtreeScope s, List<Object> args) {
        String one = "n.ltree_path <@ ?::ltree";
        s.allowed().forEach(a -> args.add(a.ltree()));
        s.denied().forEach(d -> args.add(d.ltree()));
        return "(" + s.allowed().stream().map(a -> one).collect(Collectors.joining(" OR ")) + ")"
                + (s.denied().isEmpty() ? "" : " AND NOT (" + s.denied().stream().map(d -> one).collect(Collectors.joining(" OR ")) + ")");
    }
}
