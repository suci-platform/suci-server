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
 * Searching by words is {@link WordsLane}'s and by meaning {@link MeaningLane}'s (S11 search speed); {@link #rank} stays as the reference their
 * tests compare with.
 */
final class KeywordSearch {

    /** At most this many passages are ranked. Past it the query's rarest terms choose which, and the answer says it was cut. */
    static final int MOST = 1_000;
    /**
     * An as-of search asks the publication rule of every document in scope (S11 speed §7: 2,000 until the bench sets the largest size with p95
     * under 3 s).
     */
    static final int MOST_VOLUMES_AS_OF = 2_000;
    /** How many passages a lane proposes by concept. */
    static final int NEAREST = 100;

    /**
     * What to search: {@code validAt} and {@code knownAt} both null for now. {@code editions}, as of a time only: the Editions the reader would
     * have seen of the scope's documents ({@link #editions}), mapped once a search and shared by its lanes; null until mapped.
     */
    /**
     * @param everything planned: the reader reads every Library of the installation whole, nothing denied, so nothing in the shared indexes is
     *     hidden from them; only then may a lane use an index route (S11 search speed, R2 routes). Its passages are then not counted (0).
     */
    record Scope(SubtreeScope nodes, Instant validAt, Instant knownAt, List<UUID> editions, ScopeDocs.Cover cover, long passages, boolean everything) {
        Scope(SubtreeScope nodes, Instant validAt, Instant knownAt) {
            this(nodes, validAt, knownAt, null, null, -1, false);
        }

        Scope(SubtreeScope nodes, Instant validAt, Instant knownAt, List<UUID> editions) {
            this(nodes, validAt, knownAt, editions, null, -1, false);
        }

        /** A scope carved from the installation: anything short of {@link #everything}. Planned scopes only. */
        boolean carved() {
            return !everything;
        }

        boolean now() {
            return validAt == null;
        }

        Scope withEditions(List<UUID> mapped) {
            return new Scope(nodes, validAt, knownAt, List.copyOf(mapped), cover, passages, everything);
        }

        /** Whether the search has planned the scope ({@link KeywordSearch#planned}): its cover, if it has one, and its passages are known. */
        boolean planned() {
            return passages >= 0;
        }
    }

    /**
     * The scope planned once for the whole search (S11 search speed §5, and the step 0 profile: each lane used to count the scope again): its
     * cover, null for a Card too fine for keys, and its passages counted up to {@code most} ({@code most + 1}: more). Every lane takes its
     * route from these, and reads by the cover's keys.
     */
    static Scope planned(Connection c, Scope scope, long most) throws SQLException {
        if (scope.nodes().allowed().isEmpty()) {
            return new Scope(scope.nodes(), scope.validAt(), scope.knownAt(), scope.editions(), null, 0, false);
        }
        PlanGuard.apply(c);
        ScopeDocs.Cover cover;
        try {
            cover = ScopeDocs.cover(c, scope.nodes());
        } catch (ScopeDocs.TooFine e) {
            cover = null;
        }
        boolean everything = cover != null && cover.whole() && everyLibrary(c, cover.partitions());
        long passages = everything ? 0 : cover != null ? ScopeDocs.passages(c, cover, most) : ScopeDocs.passages(c, scope.nodes(), most);
        return new Scope(scope.nodes(), scope.validAt(), scope.knownAt(), scope.editions(), cover, passages, everything);
    }

    /**
     * Whether these are all the Libraries there are. Reads the Libraries only (their own index): a reader missing one learns no more than that
     * another Library exists, from getting the safe routes (LIMITS).
     */
    static boolean everyLibrary(Connection c, List<UUID> libraries) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT NOT EXISTS (SELECT 1 FROM library_nodes n WHERE n.node_type = 'LIBRARY' AND n.node_id <> ALL (?::uuid[]))")) {
            ps.setString(1, ScopeDocs.uuids(libraries));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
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

    /**
     * The passages in scope that name one of the concepts, whatever words they use for it: those that name an asked one first, then by how
     * often. Terms are read as recorded by {@code knownAt}.
     */
    static List<Long> about(Connection c, Scope scope, Collection<String> asked, Collection<String> near) throws SQLException {
        List<Object> args = new ArrayList<>();
        String at = "split_part(substr(%s.span_ref, 6), ',', %d)::int";
        String terms = " JOIN extractions e ON e.card_id = k.card_id AND e.tier = 1 AND e.kind = 'TERM' AND e.label = ANY (?) AND "
                + at.formatted("e", 1) + " >= " + at.formatted("k", 1) + " AND " + at.formatted("e", 1) + " < " + at.formatted("k", 2);
        List<String> all = new ArrayList<>(asked);
        all.addAll(near);
        args.add(all);
        String sql;
        if (scope.now()) {
            sql = "SELECT k.chunk_id FROM chunk_index i JOIN library_nodes n ON n.node_id = i.volume_node_id JOIN catalog_chunks k ON k.chunk_id = i.chunk_id" + terms
                    + " WHERE (i.window_to IS NULL OR i.window_to > now()) AND " + ScopeDocs.in(scope.nodes(), args);
        } else {
            // the Editions mapped once for the search: they are the scope's, so the scope is not asked again here
            args.add((scope.editions() != null ? scope.editions() : editions(c, scope)).toArray(new UUID[0]));
            sql = "SELECT k.chunk_id FROM catalog_chunks k" + terms + " AND e.recorded_at <= " + ReaderSql.ts(scope.knownAt()) + " WHERE k.card_id = ANY (?)";
        }
        sql += " GROUP BY k.chunk_id ORDER BY bool_or(e.label = ANY (?)) DESC, count(*) DESC, k.chunk_id LIMIT " + NEAREST;
        args.add(new ArrayList<>(asked));
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(c, ps, args);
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
     * The Editions the reader would have seen at the scope's time of each document in scope (an as-of search), in one statement; a search maps
     * them once and its lanes read those Editions' passages.
     */
    static List<UUID> editions(Connection c, Scope scope) throws SQLException {
        if (scope.now()) {
            throw new IllegalArgumentException("a search of now reads chunk_index");
        }
        List<Object> args = new ArrayList<>();
        String edition = ReaderSql.editionOf("n.node_id", ReaderSql.ts(scope.validAt()), ReaderSql.ts(scope.knownAt()));
        ScopeDocs.Cover cover = pastCover(c, scope);
        String sql = cover != null
                ? ScopeDocs.with(cover, args) + "SELECT e FROM (SELECT " + edition + " AS e FROM docs n) x WHERE e IS NOT NULL ORDER BY e"
                : "SELECT e FROM (SELECT " + edition + " AS e FROM library_nodes n WHERE n.node_type = 'VOLUME' AND " + ScopeDocs.in(scope.nodes(), args)
                        + ") x WHERE e IS NOT NULL ORDER BY e";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ScopeDocs.bind(ps, 1, args);
            List<UUID> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getObject(1, UUID.class));
                }
            }
            return out;
        }
    }

    /** Binds the arguments in order; a list is bound as a text array, and a {@code UUID[]} as a uuid array. */
    private static void bind(Connection c, PreparedStatement ps, List<Object> args) throws SQLException {
        int p = 1;
        for (Object a : args) {
            if (a instanceof UUID[] ids) {
                ps.setArray(p++, c.createArrayOf("uuid", ids));
            } else if (a instanceof List<?> l) {
                ps.setArray(p++, c.createArrayOf("text", l.toArray()));
            } else {
                ps.setObject(p++, a);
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
        ScopeDocs.Cover cover = scope.nodes().allowed().isEmpty() ? null : pastCover(c, scope);
        String sql = cover != null ? ScopeDocs.with(cover, args) + "SELECT count(*) FROM (SELECT 1 FROM docs LIMIT " + (MOST_VOLUMES_AS_OF + 1) + ") x"
                : "SELECT count(*) FROM (SELECT 1 FROM library_nodes n WHERE n.node_type = 'VOLUME' AND " + in(scope.nodes(), args) + " LIMIT "
                        + (MOST_VOLUMES_AS_OF + 1) + ") x";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1) > MOST_VOLUMES_AS_OF;
            }
        }
    }

    /**
     * The documents of an as-of scope come from its cover, as a search of now's do: a denied subtree is never opened, so mapping the scope to
     * Editions does not take longer for what is hidden there. Under the full plan guard: these are keyed reads of the tree. Null for a Card
     * too fine for keys (the old walk of the allowed subtrees).
     */
    private static ScopeDocs.Cover pastCover(Connection c, Scope scope) throws SQLException {
        PlanGuard.apply(c);
        try {
            return ScopeDocs.cover(c, scope.nodes());
        } catch (ScopeDocs.TooFine e) {
            return null;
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
