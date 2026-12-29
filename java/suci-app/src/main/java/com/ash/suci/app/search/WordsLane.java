// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.persistence.PgChunks;
import com.ash.suci.persistence.ReaderSql;
import com.ash.suci.query.lexical.Analyzer;
import com.ash.suci.query.lexical.Bm25;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Search by words (S11 search speed, R2 routes): the GIN index and the frozen statistics, in one statement for all languages, by one of two
 * routes taken from the scope as the search planned it.
 * <ul>
 * <li><b>gin</b> (S12, GIN-first): a carved scope of now when {@code suci.search.words-gin-first} is on (off by default: not yet through
 * its leakage gate). One scan of the keyword
 * index a language and term, with the cover's keys in the same scan ({@code scope_keys &&}), so the index intersects the term's matches with
 * the scope itself and only rows in scope reach the table: no row's terms are read to match. The same passages as the scope route. Its index
 * work follows the term's matches in the whole partition (compressed posting lists, skipped through); what it reads from the table follows the
 * scope's own matches only. It ships only after its own leakage run (S12 contract §4a).</li>
 * <li><b>scope</b>: every search as of a time, and every carved scope of now while GIN-first is off. The cover's documents are read by key and their
 * passages by document; past {@link KeywordSearch#MOST} matches the rarest terms choose, and within a term the lowest passage numbers. Its cost,
 * its answer and its timing depend on passages in scope only; its time grows with the scope (LIMITS). Matching reads the inline
 * {@code lex_terms} (no positions), never the out-of-line {@code lex}.</li>
 * <li><b>stop</b>: only when nothing in the index is hidden from the reader ({@link KeywordSearch.Scope#everything}). One branch per term
 * through the GIN bitmap, each stopping at {@code MOST + 1} passages; Java takes the terms rarest first. In a cut answer, a common term's
 * passages are the first in storage order.</li>
 * </ul>
 * What is found is a proposal only: {@link KeywordSearch#confirm} decides what is shown. Scoring reads the full {@code lex} of the passages
 * proposed, and of no others.
 */
final class WordsLane {

    enum Route {
        SCOPE, STOP, GIN
    }

    /** One language's part of the query: its terms rarest first, and the statistics they are weighed by. */
    private record Group(String lang, List<String> query, Bm25.Statistics stats) {
    }

    private WordsLane() {
    }

    /**
     * The passages of every language, ranked together: the query is read as each language would ({@code terms} by {@link Analyzer#group}), and
     * finds the passages of that language only, by that language's statistics. The scope is planned here if the search has not.
     */
    static KeywordSearch.Ranked rank(Connection c, KeywordSearch.Scope scope, Map<String, ? extends Collection<String>> terms, Function<String, Bm25.Statistics> stats)
            throws SQLException {
        if (scope.nodes().allowed().isEmpty()) {
            return new KeywordSearch.Ranked(List.of(), false);
        }
        KeywordSearch.Scope s = planned(c, scope);
        return rank(c, s, s.now() ? s.cover() : null, terms, stats, route(s), KeywordSearch.MOST);
    }

    /** The scope as planned by the search, or planned here (a test, a caller without a search). As of a time there is nothing to plan. */
    static KeywordSearch.Scope planned(Connection c, KeywordSearch.Scope scope) throws SQLException {
        return !scope.now() || scope.planned() ? scope : KeywordSearch.planned(c, scope, LibrarySearch.MOST_CARVED);
    }

    /** The route the scope takes, planning it first if the search has not. */
    static Route route(Connection c, KeywordSearch.Scope scope) throws SQLException {
        return route(planned(c, scope));
    }

    /** The route for a planned scope, GIN-first off (the default): see {@link #route(KeywordSearch.Scope, boolean)}. */
    static Route route(KeywordSearch.Scope scope) {
        return route(scope, false);
    }

    /**
     * The route for a planned scope: the stop route only when nothing in the index is hidden from the reader; a carved scope of now GIN-first
     * when {@code ginFirst}, else by its documents; the past by its documents. Reads nothing.
     */
    static Route route(KeywordSearch.Scope scope, boolean ginFirst) {
        if (!scope.now()) {
            return Route.SCOPE;                                       // the past has no index: it is read from the scope's documents
        }
        if (!scope.planned()) {
            throw new IllegalArgumentException("the scope is not planned");
        }
        return scope.everything() ? Route.STOP : ginFirst ? Route.GIN : Route.SCOPE;
    }

    /**
     * {@link #rank} by a given route, ranking at most {@code most} passages a language. The stop route is refused for a carved scope: its index
     * holds rows hidden from the reader.
     */
    static KeywordSearch.Ranked rank(Connection c, KeywordSearch.Scope scope, Map<String, ? extends Collection<String>> terms, Function<String, Bm25.Statistics> stats,
            Route route, int most) throws SQLException {
        if (scope.nodes().allowed().isEmpty()) {
            return new KeywordSearch.Ranked(List.of(), false);
        }
        KeywordSearch.Scope s = planned(c, scope);
        return rank(c, s, s.now() ? s.cover() : null, terms, stats, route, most);
    }

    /**
     * {@link #rank} by a given route over the scope's cover (null as of a time), ranking at most {@code most} passages a language.
     * Every statement runs under the plan guard.
     */
    static KeywordSearch.Ranked rank(Connection c, KeywordSearch.Scope scope, ScopeDocs.Cover cover, Map<String, ? extends Collection<String>> terms,
            Function<String, Bm25.Statistics> stats, Route route, int most) throws SQLException {
        List<Group> groups = new ArrayList<>();
        for (String lang : new TreeSet<>(terms.keySet())) {
            if (!lang.equals(Analyzer.OTHER) && !Analyzer.LANGUAGES.contains(lang)) {
                throw new IllegalArgumentException("There is no language " + lang + " in search.");
            }
            Bm25.Statistics s = stats.apply(lang);
            List<String> query = terms.get(lang).stream().distinct()
                    .sorted(Comparator.<String>comparingDouble(t -> -s.idf().getOrDefault(t, s.highestIdf())).thenComparing(Comparator.naturalOrder())).toList();
            if (!query.isEmpty()) {
                groups.add(new Group(lang, query, s));
            }
        }
        if (groups.isEmpty() || scope.nodes().allowed().isEmpty() || cover != null && cover.empty()) {
            return new KeywordSearch.Ranked(List.of(), false);
        }
        if (route == Route.STOP && !(scope.now() && scope.planned() && scope.everything())) {
            throw new IllegalArgumentException("the stop route reads an index holding rows hidden from this reader");
        }
        if (route == Route.GIN && !(scope.now() && scope.planned())) {
            throw new IllegalArgumentException("the GIN-first route is for a planned search of now");
        }
        PlanGuard.apply(c, scope.now());
        if (scope.now() && cover == null) {
            throw new IllegalArgumentException("a search of now reads by its scope's cover");
        }
        List<UUID> libraries = !scope.now() ? List.of() : cover.partitions();
        if (scope.now() && libraries.isEmpty()) {
            return new KeywordSearch.Ranked(List.of(), false);
        }
        List<List<Long>> chosen = new ArrayList<>();
        boolean cut = switch (route) {
            case SCOPE -> byScope(c, scope, cover, groups, libraries, most, chosen);
            case GIN -> byIndex(c, cover, groups, libraries, most, chosen);
            case STOP -> byTerm(c, scope, cover, groups, libraries, most, chosen);
        };
        List<Map<Long, Bm25.Passage>> passages = read(c, scope, groups, libraries, chosen);
        List<Bm25.Hit> all = new ArrayList<>();
        for (int g = 0; g < groups.size(); g++) {
            Map<Long, Bm25.Passage> found = new LinkedHashMap<>();
            for (long id : chosen.get(g)) {
                Bm25.Passage p = passages.get(g).get(id);
                if (p != null) {                                       // gone since it was proposed (hidden, shredded): no hit
                    found.put(id, p);
                }
            }
            all.addAll(Bm25.rank(groups.get(g).query(), found.values(), groups.get(g).stats(), found.size()));
        }
        all.sort(Bm25.BEST_FIRST);
        return new KeywordSearch.Ranked(all, cut);
    }

    /** The row is of this group's language: by the indexed {@code lang_group} in the search copy, by {@code lang} in the passages themselves. */
    private static String lang(KeywordSearch.Scope scope, String alias, String lang) {
        return scope.now() ? alias + ".lang_group = '" + lang + "'" : lang(alias, lang);
    }

    /** {@code i.lang} is of this group's language; a language without a stemmer counts as {@link Analyzer#OTHER}. */
    private static String lang(String alias, String lang) {
        return lang.equals(Analyzer.OTHER)
                ? "NOT " + alias + ".lang = ANY ('{" + String.join(",", Analyzer.LANGUAGES) + "}'::text[])"
                : alias + ".lang = '" + lang + "'";
    }

    private static String any(List<String> terms) {
        return terms.stream().map(PgChunks::quoted).collect(Collectors.joining(" | "));
    }

    /**
     * The scope route: one statement over the scope's documents. Within a language, the passages that match the rarest term come first, then
     * those of the next, each in passage number order; the first {@code most} are kept, the same passages as the whole scope would give.
     */
    private static boolean byScope(Connection c, KeywordSearch.Scope scope, ScopeDocs.Cover cover, List<Group> groups, List<UUID> libraries, int most,
            List<List<Long>> chosen) throws SQLException {
        List<Object> args = new ArrayList<>();
        // now, the cover's documents by key; as of a time (no cover), the allowed subtrees walked
        StringBuilder sql = new StringBuilder(scope.now() ? ScopeDocs.withKeyed(cover, args) : ScopeDocs.with(scope.nodes(), args));
        StringBuilder g = new StringBuilder("CASE"), r = new StringBuilder("CASE"), match = new StringBuilder();
        List<Object> rArgs = new ArrayList<>(), matchArgs = new ArrayList<>();
        for (int k = 0; k < groups.size(); k++) {
            Group group = groups.get(k);
            g.append(" WHEN ").append(lang(scope, "i", group.lang())).append(" THEN ").append(k);
            r.append(" WHEN ").append(lang(scope, "i", group.lang())).append(" THEN CASE");
            for (int t = 0; t < group.query().size(); t++) {
                r.append(" WHEN i.lex @@ ?::tsquery THEN ").append(t);
                rArgs.add(PgChunks.quoted(group.query().get(t)));
            }
            r.append(" END");
            match.append(k == 0 ? "" : " OR ").append("(").append(lang(scope, "i", group.lang())).append(" AND i.lex @@ ?::tsquery)");
            matchArgs.add(any(group.query()));
        }
        g.append(" END");
        r.append(" END");
        // as of a time, the Editions the search mapped once for all its lanes (S11 speed §7), when it did
        List<String> partitions = scope.now() ? ScopeDocs.partitions(c, libraries) : List.of();
        if (scope.now() && partitions.isEmpty()) {
            return false;
        }
        String from = scope.now()
                // each document's rows by the document's key in the partitions named, the document outer (the fence, OFFSET 0): no condition
                // on the Library is left, so nothing can read a partition by it, which walks its primary key (chunk_id, library_id), hidden
                // rows included, and the plan cannot turn on statistics that count them
                ? "FROM docs CROSS JOIN LATERAL (SELECT * FROM (" + partitions.stream().map(p -> "SELECT i.chunk_id, i.lang_group, i.lex_terms AS lex FROM " + p
                        + " i WHERE i.volume_node_id = docs.node_id AND (i.window_to IS NULL OR i.window_to > now())").collect(java.util.stream.Collectors.joining(" UNION ALL "))
                        + ") u OFFSET 0) i WHERE TRUE"
                : scope.editions() != null ? "FROM catalog_chunks i WHERE i.card_id = ANY (?)"
                : "FROM docs JOIN catalog_cards cc ON cc.card_id = " + ReaderSql.editionOf("docs.node_id", ReaderSql.ts(scope.validAt()), ReaderSql.ts(scope.knownAt()))
                        + " JOIN catalog_chunks i ON i.card_id = cc.card_id WHERE TRUE";
        sql.append(", m AS MATERIALIZED (SELECT i.chunk_id, ").append(g).append(" AS g, ").append(r).append(" AS r ").append(from)
                .append(" AND (").append(match).append(")) SELECT g, chunk_id FROM (");
        for (int k = 0; k < groups.size(); k++) {
            sql.append(k == 0 ? "" : " UNION ALL ").append("(SELECT g, r, chunk_id FROM m WHERE g = ").append(k).append(" ORDER BY r, chunk_id LIMIT ").append(most + 1)
                    .append(")");
        }
        sql.append(") x ORDER BY g, r, chunk_id");
        args.addAll(rArgs);
        if (scope.editions() != null && !scope.now()) {
            args.add(c.createArrayOf("uuid", scope.editions().toArray()));
        }
        args.addAll(matchArgs);
        for (int k = 0; k < groups.size(); k++) {
            chosen.add(new ArrayList<>());
        }
        if (scope.now()) {
            PlanGuard.byDocument(c);                                   // the scope's documents' rows by their key, never the GIN of the partition
        }
        try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
            ScopeDocs.bind(ps, 1, args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    chosen.get(rs.getInt(1)).add(rs.getLong(2));
                }
            }
        } finally {
            if (scope.now()) {
                PlanGuard.bitmapScans(c);
            }
        }
        boolean cut = false;
        for (List<Long> ids : chosen) {
            if (ids.size() > most) {
                ids.removeLast();
                cut = true;
            }
        }
        return cut;
    }

    /**
     * The GIN-first route (S12 contract §4a item 1): one statement, a branch for each language's term in each partition of the cover, each one
     * scan of {@code GIN (lang_group, lex_terms, scope_keys)} with all three conditions in the index, so the index itself intersects the term's
     * matches with the cover's keys and the table is read only for rows in scope. No row's terms are read. Then, as the scope route ranks: within
     * a language a passage counts under the rarest term it matches, and the first {@code most} by that term and passage number are kept.
     */
    private static boolean byIndex(Connection c, ScopeDocs.Cover cover, List<Group> groups, List<UUID> libraries, int most, List<List<Long>> chosen)
            throws SQLException {
        for (int k = 0; k < groups.size(); k++) {
            chosen.add(new ArrayList<>());
        }
        List<String> partitions = ScopeDocs.partitions(c, libraries);
        if (partitions.isEmpty()) {
            return false;
        }
        List<Object> args = new ArrayList<>();
        args.add(ScopeDocs.uuids(ScopeDocs.keys(cover)));
        // the keys bound once, as a parameter every branch's index condition reads (an InitPlan): the plan has one shape whatever their number
        StringBuilder sql = new StringBuilder("WITH k AS MATERIALIZED (SELECT ?::uuid[] AS keys), b AS MATERIALIZED (");
        int branch = 0;
        for (int g = 0; g < groups.size(); g++) {
            for (int t = 0; t < groups.get(g).query().size(); t++) {
                for (String p : partitions) {
                    sql.append(branch++ == 0 ? "" : " UNION ALL ").append("SELECT ").append(g).append(" AS g, ").append(t).append(" AS r, i.chunk_id FROM ").append(p)
                            .append(" i WHERE i.lang_group = '").append(groups.get(g).lang()).append("' AND i.lex_terms @@ ?::tsquery AND i.scope_keys && (SELECT keys FROM k)")
                            .append(" AND (i.window_to IS NULL OR i.window_to > now())");
                    args.add(PgChunks.quoted(groups.get(g).query().get(t)));
                }
            }
        }
        sql.append("), m AS (SELECT g, min(r) AS r, chunk_id FROM b GROUP BY g, chunk_id) SELECT g, chunk_id FROM (");
        for (int g = 0; g < groups.size(); g++) {
            sql.append(g == 0 ? "" : " UNION ALL ").append("(SELECT g, r, chunk_id FROM m WHERE g = ").append(g).append(" ORDER BY r, chunk_id LIMIT ").append(most + 1)
                    .append(")");
        }
        sql.append(") x ORDER BY g, r, chunk_id");
        PlanGuard.bitmapOnly(c);                                       // the keyword index's bitmap only: the one index every condition is in
        try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
            ScopeDocs.bind(ps, 1, args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    chosen.get(rs.getInt(1)).add(rs.getLong(2));
                }
            }
        } finally {
            PlanGuard.indexScans(c);
        }
        boolean cut = false;
        for (List<Long> ids : chosen) {
            if (ids.size() > most) {
                ids.removeLast();
                cut = true;
            }
        }
        return cut;
    }

    /**
     * The stop route: one statement, a branch for each language's term, each stopping at {@code most + 1} passages in scope. Then, a language
     * at a time, its terms rarest first until {@code most} passages are kept.
     */
    private static boolean byTerm(Connection c, KeywordSearch.Scope scope, ScopeDocs.Cover cover, List<Group> groups, List<UUID> libraries, int most,
            List<List<Long>> chosen) throws SQLException {
        // the cover's keys on the row, hashed, no join
        List<Object> scopeArgs = new ArrayList<>();
        String from = "FROM chunk_index i WHERE " + ScopeDocs.rows("i", cover, scopeArgs);
        StringBuilder sql = new StringBuilder("SELECT b, chunk_id FROM (");
        List<Object> args = new ArrayList<>();
        List<int[]> branches = new ArrayList<>();                     // group, term
        for (int k = 0; k < groups.size(); k++) {
            for (int t = 0; t < groups.get(k).query().size(); t++) {
                int b = branches.size();
                branches.add(new int[] {k, t});
                // the language leads the index: a branch reads its own language's matches only
                sql.append(b == 0 ? "" : " UNION ALL ").append("(SELECT ").append(b).append(" AS b, i.chunk_id ").append(from)
                        .append(" AND (i.window_to IS NULL OR i.window_to > now()) AND ").append(lang(scope, "i", groups.get(k).lang()))
                        .append(" AND i.lex_terms @@ ?::tsquery LIMIT ").append(most + 1).append(")");
                args.addAll(scopeArgs);
                args.add(PgChunks.quoted(groups.get(k).query().get(t)));
            }
        }
        sql.append(") x");
        List<List<Long>> byBranch = new ArrayList<>();
        branches.forEach(b -> byBranch.add(new ArrayList<>()));
        PlanGuard.bitmapOnly(c);                                       // each branch through the GIN bitmap only (no ORDER BY: storage order)
        try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
            ScopeDocs.bind(ps, 1, args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    byBranch.get(rs.getInt(1)).add(rs.getLong(2));
                }
            }
        } finally {
            PlanGuard.indexScans(c);
        }
        boolean cut = false;
        for (int k = 0; k < groups.size(); k++) {
            Set<Long> all = new LinkedHashSet<>();
            for (int b = 0; b < branches.size(); b++) {
                if (branches.get(b)[0] == k) {
                    all.addAll(byBranch.get(b));
                }
            }
            if (all.size() <= most) {
                chosen.add(new ArrayList<>(all));
                continue;
            }
            cut = true;
            Set<Long> kept = new LinkedHashSet<>();
            for (int b = 0; b < branches.size() && kept.size() < most; b++) {   // the rarest first; within a term, storage order
                if (branches.get(b)[0] == k) {
                    for (long id : byBranch.get(b)) {
                        if (kept.size() == most) {
                            break;
                        }
                        kept.add(id);
                    }
                }
            }
            chosen.add(new ArrayList<>(kept));
        }
        return cut;
    }

    /** The chosen passages' lengths and how often each has each of its language's query terms, read by passage number. */
    private static List<Map<Long, Bm25.Passage>> read(Connection c, KeywordSearch.Scope scope, List<Group> groups, List<UUID> libraries, List<List<Long>> chosen)
            throws SQLException {
        List<Map<Long, Bm25.Passage>> out = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        List<Integer> of = new ArrayList<>();
        for (int k = 0; k < groups.size(); k++) {
            out.add(new HashMap<>());
            for (long id : chosen.get(k)) {
                ids.add(id);
                of.add(k);
            }
        }
        if (ids.isEmpty()) {
            return out;
        }
        StringBuilder terms = new StringBuilder("CASE s.g");
        for (int k = 0; k < groups.size(); k++) {
            terms.append(" WHEN ").append(k).append(" THEN ?::text[]");
        }
        terms.append(" END");
        String join = scope.now() ? "JOIN chunk_index i ON i.chunk_id = s.id AND i.library_id = ANY (?)" : "JOIN catalog_chunks i ON i.chunk_id = s.id";
        String sql = "SELECT s.g, i.chunk_id, i.lex_length, (SELECT string_agg(u.lexeme || ' ' || cardinality(u.positions), ' ') FROM unnest(i.lex) u "
                + "WHERE u.lexeme = ANY (" + terms + ")) FROM unnest(?::bigint[], ?::int[]) s(id, g) " + join;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int p = 1;
            for (Group group : groups) {
                ps.setArray(p++, c.createArrayOf("text", group.query().toArray()));
            }
            ps.setArray(p++, c.createArrayOf("bigint", ids.toArray()));
            ps.setArray(p++, c.createArrayOf("integer", of.toArray()));
            if (scope.now()) {
                ps.setArray(p, c.createArrayOf("uuid", libraries.toArray()));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Integer> counts = new HashMap<>();
                    String found = rs.getString(4);
                    if (found != null) {
                        String[] f = found.split(" ");
                        for (int i = 0; i < f.length; i += 2) {
                            counts.put(f[i], Integer.parseInt(f[i + 1]));
                        }
                    }
                    out.get(rs.getInt(1)).put(rs.getLong(2), new Bm25.Passage(rs.getLong(2), rs.getInt(3), counts));
                }
            }
        }
        return out;
    }
}
