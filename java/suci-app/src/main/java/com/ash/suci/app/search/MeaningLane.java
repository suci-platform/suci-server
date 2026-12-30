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
 * Search by meaning in one reader's scope (S11 search speed, R2 routes): the passages whose vectors are nearest the query's, nearest first. The
 * route comes from the scope as the search planned it once ({@link KeywordSearch#planned}):
 * <ul>
 * <li>{@link Route#UNFILTERED} only when nothing in the index is hidden from the reader ({@link KeywordSearch.Scope#everything}: every Library,
 * whole): the approximate index, with the Library as the only filter.</li>
 * <li>{@link Route#EXACT} for every carved scope, whatever its size: every passage of the cover's documents is compared by Hamming distance over
 * its bits ({@code chunk_bits}), and the nearest {@link #RERANK} are ranked again by their full vector. Only in-scope rows are read, and nothing
 * denied is opened, so neither the answer nor its time depends on hidden passages; binary vectors are lossy, so recall is a little under 1. Its
 * time grows with the scope (LIMITS); a scope over {@link LibrarySearch#MOST_CARVED} passages is refused.</li>
 * <li>{@link Route#AS_OF}: every distance of the passages of the Editions the reader would have seen ({@link KeywordSearch#editions}).</li>
 * </ul>
 * The filtered index route is gone: an approximate index shared with hidden rows walked them, and under many hidden near-duplicates it gave
 * slow or empty answers (the 1M leakage run). Every statement runs under {@link PlanGuard}, and the model id is written in as a literal, so the
 * index, which is partial on it, is usable.
 */
final class MeaningLane {

    /** How many of the nearest by bits are ranked again by their full vector. */
    static final int RERANK = 1_000;
    /** How far the approximate index looks ({@code hnsw.ef_search}); the bench sweeps 200, 400 and 800 (1M: whole Library recall@10 0.96 at 200). */
    static final int EF_SEARCH = 200;
    static final int NEAREST = 100;
    private static final Pattern MODEL_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");

    enum Route {
        EXACT("exact"), UNFILTERED("unfiltered"), AS_OF("as of");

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

    /** {@link #nearest(Connection, KeywordSearch.Scope, String, String)} with the server's {@code hnsw.ef_search} ({@code suci.search.ef-search}). */
    static List<Long> nearest(Connection c, KeywordSearch.Scope scope, String vector, String model, int efSearch) throws SQLException {
        KeywordSearch.Scope s = planned(c, scope);
        return nearest(c, s, vector, model, route(s), RERANK, efSearch);
    }

    /**
     * The search's own call (S15, review L5): the statement casts to the model's size, never one counted from the vector, and a query vector of
     * another size (made for a model switched away from between two reads) finds nothing rather than failing on every row.
     */
    static List<Long> nearest(Connection c, KeywordSearch.Scope scope, String vector, com.ash.suci.persistence.PgVectors.Model model, int efSearch)
            throws SQLException {
        if (dimensions(vector) != model.dimensions()) {
            return List.of();
        }
        return nearest(c, scope, vector, model.id(), efSearch);
    }

    /** The nearest passages by the route the scope takes; plans the scope first if the search has not. */
    static Near search(Connection c, KeywordSearch.Scope scope, String vector, String model) throws SQLException {
        KeywordSearch.Scope s = planned(c, scope);
        Route route = route(s);
        return new Near(nearest(c, s, vector, model, route, RERANK, EF_SEARCH), route);
    }

    /** The scope as planned by the search, or planned here when it was not (a caller that searches by meaning alone). */
    static KeywordSearch.Scope planned(Connection c, KeywordSearch.Scope scope) throws SQLException {
        return scope.planned() || !scope.now() ? scope : KeywordSearch.planned(c, scope, LibrarySearch.MOST_CARVED);
    }

    /** The route the scope takes, planning it first if the search has not. */
    static Route route(Connection c, KeywordSearch.Scope scope) throws SQLException {
        return route(planned(c, scope));
    }

    /** The route for a planned scope: the index only when nothing in it is hidden from the reader. */
    static Route route(KeywordSearch.Scope scope) {
        if (!scope.now()) {
            return Route.AS_OF;
        }
        if (!scope.planned()) {
            throw new IllegalArgumentException("the scope is not planned");
        }
        return scope.everything() ? Route.UNFILTERED : Route.EXACT;
    }

    static List<Long> nearest(Connection c, KeywordSearch.Scope scope, String vector, String model, Route route, int rerank) throws SQLException {
        return nearest(c, scope, vector, model, route, rerank, EF_SEARCH);
    }

    /**
     * The nearest passages by the given route. {@link Route#UNFILTERED} is refused for a carved scope (it would walk hidden rows), and
     * {@link Route#AS_OF} for a search of now.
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
        if (route == Route.UNFILTERED) {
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
        // S15: vectors have no size in the table; each model's index is on the vector cast to its size, so the unfiltered route writes that
        // cast on both sides for the planner to match it (the query vector's size is the model's: the search's call checks it, review L5)
        String sized = "::halfvec(" + dimensions(vector) + ")";
        if ((route == Route.AS_OF) != !scope.now() || route == Route.UNFILTERED && !scope.everything()) {
            throw new IllegalArgumentException("route " + route + " does not fit this scope");
        }
        ScopeDocs.Cover cover = scope.cover();
        List<Object> args = new ArrayList<>();
        String now = " AND (i.window_to IS NULL OR i.window_to > now())";
        String text = switch (route) {
            case EXACT -> {
                // the cover's documents by key
                String with = ScopeDocs.withKeyed(cover, args);
                args.add(vector);
                args.add(cover.partitions());
                args.add(vector);
                yield with + ", near AS MATERIALIZED (SELECT b.chunk_id FROM docs d CROSS JOIN LATERAL (SELECT b.chunk_id, b.bits FROM chunk_bits b "
                        + "WHERE b.volume_node_id = d.node_id AND b.model_id = " + m + " OFFSET 0) b ORDER BY b.bits <~> binary_quantize(?::halfvec), b.chunk_id LIMIT " + rerank + ") "
                        // each passage by its key, the passage outer (the fence keeps the planner from reading the partition by the Library)
                        + "SELECT i.chunk_id FROM near CROSS JOIN LATERAL (SELECT i.chunk_id, i.embedding FROM chunk_index i WHERE i.chunk_id = near.chunk_id "
                        + "AND i.library_id = ANY (?) AND i.model_id = " + m + now + " OFFSET 0) i ORDER BY (i.embedding <#> ?::halfvec) + 0, i.chunk_id LIMIT " + NEAREST;
            }
            case UNFILTERED -> {
                args.add(vector);
                args.add(cover.partitions());
                yield "SELECT chunk_id FROM (SELECT i.chunk_id, i.embedding" + sized + " <#> ?" + sized + " AS far FROM chunk_index i WHERE i.library_id = ANY (?) AND i.model_id = "
                        + m + now + " ORDER BY far LIMIT " + NEAREST + ") x ORDER BY far + 0, chunk_id";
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

    /** How many dimensions a vector written as PostgreSQL reads it ({@code [a, b, ...]}) has: written into a statement, so only a count. */
    static int dimensions(String vector) {
        if (vector == null || !vector.startsWith("[") || !vector.endsWith("]") || vector.length() < 3) {
            throw new IllegalArgumentException("not a vector");
        }
        int n = 1;
        for (int i = 0; i < vector.length(); i++) {
            if (vector.charAt(i) == ',') {
                n++;
            }
        }
        return n;
    }

    /** The model id as an SQL literal; it comes from {@code embed_models}, and is checked again here so it can only be a name. */
    static String literal(String model) {
        if (model == null || !MODEL_ID.matcher(model).matches()) {
            throw new IllegalArgumentException("not a model id: " + model);
        }
        return "'" + model + "'";
    }
}
