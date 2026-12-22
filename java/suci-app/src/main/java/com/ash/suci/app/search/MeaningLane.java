// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Search by meaning in one reader's scope (S11 search speed §6): the passages whose vectors are nearest the query's, nearest first. The route
 * comes from the scope as the search planned it once ({@link KeywordSearch#planned}): the rule's shape, and the passages of the scope's own
 * documents counted by the cover's keys, never from what is outside it:
 * <ul>
 * <li>{@link Route#EXACT}, a scope of up to {@link #MOST_EXACT} passages: every passage of the cover's documents is compared by Hamming
 * distance over its bits ({@code chunk_bits}), and the nearest {@link #RERANK} are ranked again by their full vector. Only in-scope rows are
 * read, and nothing denied is opened, so neither the answer nor its time depends on hidden passages; binary vectors are lossy, so recall is a
 * little under 1.</li>
 * <li>{@link Route#UNFILTERED}, whole Libraries with nothing denied: the approximate index, with the Library as the only filter.</li>
 * <li>{@link Route#FILTERED}, every other scope: the approximate index, each row tested by the cover's hashed keys (no join), searched on
 * until enough pass. A Card too fine for keys tests each row's place in the tree instead, slowly.</li>
 * <li>{@link Route#AS_OF}: every distance of the passages of the Editions the reader would have seen ({@link KeywordSearch#editions}).</li>
 * </ul>
 * Every statement runs under {@link PlanGuard}, and the model id is written in as a literal, so the index, which is partial on it, is usable.
 */
final class MeaningLane {

    /** A scope of up to this many passages is searched exactly over bits (measured p95 123 ms at 80,000 at 1M, S11 speed §6). */
    static final long MOST_EXACT = 80_000;
    /** How many of the nearest by bits are ranked again by their full vector. */
    static final int RERANK = 1_000;
    /**
     * How far the approximate index looks ({@code hnsw.ef_search}): 200 unfiltered, 400 filtered (rows the filter drops cost depth). The bench
     * sweeps 200, 400 and 800 against the 0.9 recall gate (1M: whole Library 0.96 at 200).
     */
    static final int EF_SEARCH = 400, EF_SEARCH_UNFILTERED = 200;
    static final int NEAREST = 100;
    private static final Pattern MODEL_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");

    enum Route {
        EXACT("exact"), UNFILTERED("unfiltered"), FILTERED("filtered"), AS_OF("as of");

        final String label;

        Route(String label) {
            this.label = label;
        }
    }

    /** The nearest passages and the route that found them. */
    record Near(List<Long> ids, Route route) {
    }

    /** One statement as a route sends it, and its arguments in order (a {@code List} is bound as a uuid array). */
    record Sql(String text, List<Object> args) {
    }

    private MeaningLane() {
    }

    static List<Long> nearest(Connection c, KeywordSearch.Scope scope, String vector, String model) throws SQLException {
        return search(c, scope, vector, model).ids();
    }

    /** The nearest passages by the route the scope takes; plans the scope first if the search has not. */
    static Near search(Connection c, KeywordSearch.Scope scope, String vector, String model) throws SQLException {
        KeywordSearch.Scope s = planned(c, scope);
        Route route = route(s);
        return new Near(nearest(c, s, vector, model, route, RERANK, ef(route)), route);
    }

    /** The scope as planned by the search, or planned here when it was not (a caller that searches by meaning alone). */
    static KeywordSearch.Scope planned(Connection c, KeywordSearch.Scope scope) throws SQLException {
        return scope.planned() || !scope.now() ? scope : KeywordSearch.planned(c, scope, MOST_EXACT);
    }

    /** The route the scope takes, planning it first if the search has not: a scope of up to {@code mostExact} passages is searched exactly. */
    static Route route(Connection c, KeywordSearch.Scope scope, long mostExact) throws SQLException {
        return route(scope.planned() || !scope.now() ? scope : KeywordSearch.planned(c, scope, mostExact), mostExact);
    }

    /** The route for a planned scope: from the rule's shape, then from its passages. */
    static Route route(KeywordSearch.Scope scope) {
        return route(scope, MOST_EXACT);
    }

    static Route route(KeywordSearch.Scope scope, long mostExact) {
        if (!scope.now()) {
            return Route.AS_OF;
        }
        if (!scope.planned()) {
            throw new IllegalArgumentException("the scope is not planned");
        }
        if (ScopeDocs.wholeLibraries(scope.nodes())) {
            return Route.UNFILTERED;
        }
        return scope.passages() <= mostExact ? Route.EXACT : Route.FILTERED;
    }

    static List<Long> nearest(Connection c, KeywordSearch.Scope scope, String vector, String model, Route route, int rerank) throws SQLException {
        return nearest(c, scope, vector, model, route, rerank, ef(route));
    }

    static int ef(Route route) {
        return route == Route.UNFILTERED ? EF_SEARCH_UNFILTERED : EF_SEARCH;
    }

    /**
     * The nearest passages by the given route. {@link Route#UNFILTERED} is refused for a scope that is not whole Libraries with nothing denied, and
     * {@link Route#AS_OF} for a search of now: either would read outside the scope.
     */
    static List<Long> nearest(Connection c, KeywordSearch.Scope scope, String vector, String model, Route route, int rerank, int efSearch) throws SQLException {
        if (scope.nodes().allowed().isEmpty()) {
            return List.of();
        }
        KeywordSearch.Scope s = planned(c, scope);
        if (s.now() && s.cover() != null && s.cover().empty()) {
            return List.of();
        }
        PlanGuard.apply(c, route != Route.AS_OF);
        if (route == Route.UNFILTERED || route == Route.FILTERED) {
            try (Statement st = c.createStatement()) {
                // the index searches on past filtered-out rows (relaxed order: the outer query sorts again), to a fixed bound
                st.execute("SET LOCAL hnsw.ef_search = " + efSearch + "; SET LOCAL hnsw.iterative_scan = 'relaxed_order'; SET LOCAL hnsw.max_scan_tuples = 20000");
            }
        }
        Sql sql = statement(c, s, vector, model, route, rerank);
        try (PreparedStatement ps = c.prepareStatement(sql.text())) {
            bind(c, ps, sql.args());
            List<Long> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getLong(1));
                }
            }
            return out;
        }
    }

    /** The statement a route sends for a planned scope (the plan-shape tests EXPLAIN it). */
    static Sql statement(Connection c, KeywordSearch.Scope scope, String vector, String model, Route route, int rerank) throws SQLException {
        String m = literal(model);
        if ((route == Route.AS_OF) != !scope.now() || route == Route.UNFILTERED && !ScopeDocs.wholeLibraries(scope.nodes())) {
            throw new IllegalArgumentException("route " + route + " does not fit this scope");
        }
        ScopeDocs.Cover cover = scope.cover();
        List<Object> args = new ArrayList<>();
        String now = " AND (i.window_to IS NULL OR i.window_to > now())";
        String text = switch (route) {
            case EXACT -> {
                String with = cover != null ? ScopeDocs.with(cover, args) : ScopeDocs.with(scope.nodes(), args);
                args.add(vector);
                args.add(cover != null ? cover.partitions() : ScopeDocs.libraries(c, scope.nodes()));
                args.add(vector);
                yield with + ", near AS MATERIALIZED (SELECT b.chunk_id FROM docs d JOIN chunk_bits b ON b.volume_node_id = d.node_id WHERE b.model_id = " + m
                        + " ORDER BY b.bits <~> binary_quantize(?::halfvec)::bit(384), b.chunk_id LIMIT " + rerank + ") "
                        + "SELECT i.chunk_id FROM near JOIN chunk_index i ON i.chunk_id = near.chunk_id WHERE i.library_id = ANY (?) AND i.model_id = " + m + now
                        + " ORDER BY (i.embedding <#> ?::halfvec) + 0, i.chunk_id LIMIT " + NEAREST;
            }
            case UNFILTERED, FILTERED -> {
                args.add(vector);
                String in;
                String from = "FROM chunk_index i";
                if (cover != null) {
                    in = ScopeDocs.rows("i", cover, args);              // the cover's hashed keys: no join, nothing of the tree read
                } else {
                    args.add(ScopeDocs.libraries(c, scope.nodes()));
                    from += " JOIN library_nodes n ON n.node_id = i.volume_node_id";
                    in = "i.library_id = ANY (?)" + (route == Route.UNFILTERED ? "" : " AND " + ScopeDocs.in(scope.nodes(), args));
                }
                yield "SELECT chunk_id FROM (SELECT i.chunk_id, i.embedding <#> ?::halfvec AS far " + from + " WHERE " + in + " AND i.model_id = " + m + now
                        + " ORDER BY far LIMIT " + NEAREST + ") x ORDER BY far + 0, chunk_id";
            }
            case AS_OF -> {
                args.add(scope.editions() != null ? scope.editions() : KeywordSearch.editions(c, scope));
                args.add(vector);
                // every distance: the + 0 keeps the planner off any approximate index
                yield "SELECT k.chunk_id FROM catalog_chunks k JOIN chunk_vectors v ON v.chunk_id = k.chunk_id AND v.model_id = " + m
                        + " WHERE k.card_id = ANY (?) ORDER BY (v.embedding <#> ?::halfvec) + 0, k.chunk_id LIMIT " + NEAREST;
            }
        };
        return new Sql(text, args);
    }

    static void bind(Connection c, PreparedStatement ps, List<Object> args) throws SQLException {
        int p = 1;
        for (Object a : args) {
            if (a instanceof List<?> ids) {
                ps.setArray(p++, c.createArrayOf("uuid", ids.toArray()));
            } else {
                ps.setObject(p++, a);
            }
        }
    }

    /** The model id as an SQL literal; it comes from {@code embed_models}, and is checked again here so it can only be a name. */
    static String literal(String model) {
        if (model == null || !MODEL_ID.matcher(model).matches()) {
            throw new IllegalArgumentException("not a model id: " + model);
        }
        return "'" + model + "'";
    }
}
