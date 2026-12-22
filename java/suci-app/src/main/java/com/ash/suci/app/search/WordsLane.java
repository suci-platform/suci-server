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
 * Search by words (S11 search speed §5): the GIN index and the frozen statistics, in one statement for all languages, by one of two routes
 * chosen from the scope's own documents.
 * <ul>
 * <li><b>scope</b>: a scope of up to {@link #MOST_SCOPE} passages, and every search as of a time. Its documents are resolved once and the
 * passages read from them; past {@link KeywordSearch#MOST} matches the rarest terms choose, and within a term the lowest passage numbers. Its
 * cost, its answer and its timing depend on passages in scope only.</li>
 * <li><b>stop</b>: larger scopes. One branch per term, each stopping at {@code MOST + 1} passages in scope; Java takes the terms rarest first.
 * A term with at most {@code MOST} passages in scope gives all of them, so an answer that is not cut is the scope route's. In a cut answer,
 * a common term's passages are the first in storage order: hidden rows are skipped by the filter and never displace a visible one.</li>
 * </ul>
 * What is found is a proposal only: {@link KeywordSearch#confirm} decides what is shown.
 */
final class WordsLane {

    /** A scope of up to this many passages is searched from its documents (the bench sets it). */
    static final long MOST_SCOPE = 50_000;

    enum Route {
        SCOPE, STOP
    }

    /** One language's part of the query: its terms rarest first, and the statistics they are weighed by. */
    private record Group(String lang, List<String> query, Bm25.Statistics stats) {
    }

    private WordsLane() {
    }

    /**
     * The passages of every language, ranked together: the query is read as each language would ({@code terms} by {@link Analyzer#group}), and
     * finds the passages of that language only, by that language's statistics. The same signature as {@code KeywordSearch.rank}; it reads the
     * scope's cover and decides the route itself. A search that runs several lanes decides them once ({@link #route(KeywordSearch.Scope,
     * ScopeDocs.Cover, long, long)}) and calls {@link #rank(Connection, KeywordSearch.Scope, ScopeDocs.Cover, Map, Function, Route, int)}.
     */
    static KeywordSearch.Ranked rank(Connection c, KeywordSearch.Scope scope, Map<String, ? extends Collection<String>> terms, Function<String, Bm25.Statistics> stats)
            throws SQLException {
        if (scope.nodes().allowed().isEmpty()) {
            return new KeywordSearch.Ranked(List.of(), false);
        }
        if (scope.now() && !scope.planned()) {                         // alone (a test, a caller without a search): planned here, guarded
            scope = KeywordSearch.planned(c, scope, MOST_SCOPE);
        }
        if (scope.planned()) {                                         // the search planned the scope once, for every lane
            return rank(c, scope, scope.cover(), terms, stats, route(scope, scope.cover(), scope.passages(), MOST_SCOPE), KeywordSearch.MOST);
        }
        ScopeDocs.Cover cover = cover(c, scope);
        long passages = scope.now() && (cover == null || !cover.whole()) ? passages(c, scope, cover, MOST_SCOPE) : 0;
        return rank(c, scope, cover, terms, stats, route(scope, cover, passages, MOST_SCOPE), KeywordSearch.MOST);
    }

    /** The scope's cover; null when it is too fine for keys, and the old join is used. */
    static ScopeDocs.Cover cover(Connection c, KeywordSearch.Scope scope) throws SQLException {
        try {
            return ScopeDocs.cover(c, scope.nodes());
        } catch (ScopeDocs.TooFine e) {
            return null;
        }
    }

    private static long passages(Connection c, KeywordSearch.Scope scope, ScopeDocs.Cover cover, long most) throws SQLException {
        return cover != null ? ScopeDocs.passages(c, cover, most) : ScopeDocs.passages(c, scope.nodes(), most);
    }

    /** The route a search takes, reading its cover and passages: for a single lane, a test or the bench. */
    static Route route(Connection c, KeywordSearch.Scope scope, long mostScope) throws SQLException {
        ScopeDocs.Cover cover = cover(c, scope);
        return route(scope, cover, scope.now() ? passages(c, scope, cover, mostScope) : 0, mostScope);
    }

    /**
     * The route, decided by the shape of the reader's rule and else by the passages of the documents in scope (counted once a search, up to at
     * least {@code mostScope}), never by others. Reads nothing.
     */
    static Route route(KeywordSearch.Scope scope, ScopeDocs.Cover cover, long passages, long mostScope) {
        if (!scope.now()) {
            return Route.SCOPE;                                       // the past has no index: it is read from the scope's documents
        }
        if (cover != null ? cover.whole() : ScopeDocs.wholeLibraries(scope.nodes())) {
            return Route.STOP;
        }
        return passages <= mostScope ? Route.SCOPE : Route.STOP;
    }

    /** {@link #rank} by a given route, ranking at most {@code most} passages a language. */
    static KeywordSearch.Ranked rank(Connection c, KeywordSearch.Scope scope, Map<String, ? extends Collection<String>> terms, Function<String, Bm25.Statistics> stats,
            Route route, int most) throws SQLException {
        if (scope.now() && !scope.planned() && !scope.nodes().allowed().isEmpty()) {
            scope = KeywordSearch.planned(c, scope, MOST_SCOPE);
        }
        return rank(c, scope, scope.nodes().allowed().isEmpty() ? null : scope.planned() ? scope.cover() : cover(c, scope), terms, stats, route, most);
    }

    /**
     * {@link #rank} by a given route over the scope's cover (null: too fine, the old join), ranking at most {@code most} passages a language.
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
        PlanGuard.apply(c, scope.now());
        List<UUID> libraries = !scope.now() ? List.of() : cover != null ? cover.partitions() : ScopeDocs.libraries(c, scope.nodes());
        if (scope.now() && libraries.isEmpty()) {
            return new KeywordSearch.Ranked(List.of(), false);
        }
        List<List<Long>> chosen = new ArrayList<>();
        boolean cut = route == Route.SCOPE ? byScope(c, scope, cover, groups, libraries, most, chosen) : byTerm(c, scope, cover, groups, libraries, most, chosen);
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
        StringBuilder sql = new StringBuilder(cover != null ? ScopeDocs.with(cover, args) : ScopeDocs.with(scope.nodes(), args));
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
        String from = scope.now()
                ? "FROM docs JOIN chunk_index i ON i.volume_node_id = docs.node_id WHERE i.library_id = ANY (?) AND (i.window_to IS NULL OR i.window_to > now())"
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
        if (scope.now()) {
            args.add(c.createArrayOf("uuid", libraries.toArray()));
        } else if (scope.editions() != null) {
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
     * The stop route: one statement, a branch for each language's term, each stopping at {@code most + 1} passages in scope. Then, a language
     * at a time, its terms rarest first until {@code most} passages are kept.
     */
    private static boolean byTerm(Connection c, KeywordSearch.Scope scope, ScopeDocs.Cover cover, List<Group> groups, List<UUID> libraries, int most,
            List<List<Long>> chosen) throws SQLException {
        // the cover's keys on the row, hashed, no join; a Card too fine for keys tests each row's place in the tree
        List<Object> scopeArgs = new ArrayList<>();
        String from;
        if (cover != null) {
            from = "FROM chunk_index i WHERE " + ScopeDocs.rows("i", cover, scopeArgs);
        } else {
            boolean whole = ScopeDocs.wholeLibraries(scope.nodes());
            scopeArgs.add(ScopeDocs.uuids(libraries));
            from = "FROM chunk_index i" + (whole ? "" : " JOIN library_nodes n ON n.node_id = i.volume_node_id") + " WHERE i.library_id = ANY (?::uuid[])"
                    + (whole ? "" : " AND " + ScopeDocs.in(scope.nodes(), scopeArgs));
        }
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
                        .append(" AND i.lex @@ ?::tsquery LIMIT ").append(most + 1).append(")");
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
