// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Search by meaning in one reader's scope (S11 search speed §6): the passages whose vectors are nearest the query's, nearest first. The route is
 * chosen from the reader's rule and the passages of the scope's own documents ({@link ScopeDocs#passages}), never from what is outside it:
 * <ul>
 * <li>{@link Route#EXACT}, a scope of up to {@link #MOST_EXACT} passages: every passage of the scope's documents is compared by Hamming
 * distance over its bits ({@code chunk_bits}), and the nearest {@link #RERANK} are ranked again by their full vector. Only in-scope rows are
 * read, so neither the answer nor its time depends on hidden passages; binary vectors are lossy, so recall is a little under 1.</li>
 * <li>{@link Route#UNFILTERED}, whole Libraries with nothing denied (the rule's shape alone): the approximate index, with the Library as the
 * only filter.</li>
 * <li>{@link Route#FILTERED}, every other scope: the approximate index, filtered by the scope row by row, searched on until enough pass.</li>
 * <li>{@link Route#AS_OF}: every distance of the passages of the Editions the reader would have seen ({@link KeywordSearch#editions}).</li>
 * </ul>
 * The model id is written into the statements as a literal, so the index, which is partial on it, is usable whatever plan is chosen.
 */
final class MeaningLane {

    /**
     * A scope of up to this many passages is searched exactly over bits; past it the index chooses. The design's first figure was about 1M; the
     * 1M sanity bench's route sweep (8 clients) put the exact route at p95 123 ms for 80,000 passages and 1.0 s for 720,000, so it is 150,000
     * until the 10M re-benchmark sets it (S11 speed §9).
     */
    static final long MOST_EXACT = 150_000;
    /** How many of the nearest by bits are ranked again by their full vector. */
    static final int RERANK = 1_000;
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

    private MeaningLane() {
    }

    static List<Long> nearest(Connection c, KeywordSearch.Scope scope, String vector, String model) throws SQLException {
        return search(c, scope, vector, model).ids();
    }

    static Near search(Connection c, KeywordSearch.Scope scope, String vector, String model) throws SQLException {
        Route route = route(c, scope, MOST_EXACT);
        return new Near(nearest(c, scope, vector, model, route, RERANK), route);
    }

    /** The route for the scope: from the rule's shape, then from its documents' passages only. */
    static Route route(Connection c, KeywordSearch.Scope scope, long mostExact) throws SQLException {
        if (!scope.now()) {
            return Route.AS_OF;
        }
        if (ScopeDocs.wholeLibraries(scope.nodes())) {
            return Route.UNFILTERED;
        }
        return ScopeDocs.passages(c, scope.nodes(), mostExact) <= mostExact ? Route.EXACT : Route.FILTERED;
    }

    /**
     * The nearest passages by the given route. {@link Route#UNFILTERED} is refused for a scope that is not whole Libraries with nothing denied, and
     * {@link Route#AS_OF} for a search of now: either would read outside the scope.
     */
    static List<Long> nearest(Connection c, KeywordSearch.Scope scope, String vector, String model, Route route, int rerank) throws SQLException {
        String m = literal(model);
        if (scope.nodes().allowed().isEmpty()) {
            return List.of();
        }
        if ((route == Route.AS_OF) != !scope.now() || route == Route.UNFILTERED && !ScopeDocs.wholeLibraries(scope.nodes())) {
            throw new IllegalArgumentException("route " + route + " does not fit this scope");
        }
        try (Statement st = c.createStatement()) {
            st.execute("SET LOCAL plan_cache_mode = force_custom_plan");
            if (route != Route.AS_OF) {
                // the plan reads by key, whatever the statistics say: a scan of a whole table or partition would read hidden rows, and its time
                // would follow them (in a small Library the planner prefers one)
                st.execute("SET LOCAL enable_seqscan = off; SET LOCAL enable_hashjoin = off; SET LOCAL enable_mergejoin = off");
            }
        }
        List<Object> args = new ArrayList<>();
        String sql = switch (route) {
            case EXACT -> {
                String with = ScopeDocs.with(scope.nodes(), args);
                args.add(vector);
                args.add(libraries(c, scope));
                args.add(vector);
                yield with + ", near AS MATERIALIZED (SELECT b.chunk_id FROM docs d JOIN chunk_bits b ON b.volume_node_id = d.node_id WHERE b.model_id = " + m
                        + " ORDER BY b.bits <~> binary_quantize(?::halfvec)::bit(384), b.chunk_id LIMIT " + rerank + ") "
                        + "SELECT i.chunk_id FROM near JOIN chunk_index i ON i.chunk_id = near.chunk_id WHERE i.library_id = ANY (?) AND i.model_id = " + m
                        + " AND (i.window_to IS NULL OR i.window_to > now()) ORDER BY (i.embedding <#> ?::halfvec) + 0, i.chunk_id LIMIT " + NEAREST;
            }
            case UNFILTERED -> {
                index(c, 200);
                args.add(vector);
                args.add(libraries(c, scope));
                yield "SELECT chunk_id FROM (SELECT i.chunk_id, i.embedding <#> ?::halfvec AS far FROM chunk_index i WHERE i.library_id = ANY (?) AND i.model_id = "
                        + m + " AND (i.window_to IS NULL OR i.window_to > now()) ORDER BY far LIMIT " + NEAREST + ") x ORDER BY far + 0, chunk_id";
            }
            case FILTERED -> {
                index(c, 200);
                args.add(vector);
                args.add(libraries(c, scope));
                String in = ScopeDocs.in(scope.nodes(), args);
                yield "SELECT chunk_id FROM (SELECT i.chunk_id, i.embedding <#> ?::halfvec AS far FROM chunk_index i JOIN library_nodes n ON n.node_id = i.volume_node_id "
                        + "WHERE i.library_id = ANY (?) AND i.model_id = " + m + " AND (i.window_to IS NULL OR i.window_to > now()) AND " + in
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
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int p = 1;
            for (Object a : args) {
                if (a instanceof List<?> ids) {
                    ps.setArray(p++, c.createArrayOf("uuid", ids.toArray()));
                } else {
                    ps.setObject(p++, a);
                }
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

    private static List<UUID> libraries(Connection c, KeywordSearch.Scope scope) throws SQLException {
        return ScopeDocs.libraries(c, scope.nodes());
    }

    /** The approximate index searches on past filtered-out rows (relaxed order: the outer query sorts again), to a fixed bound. */
    private static void index(Connection c, int efSearch) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("SET LOCAL hnsw.ef_search = " + efSearch + "; SET LOCAL hnsw.iterative_scan = 'relaxed_order'; SET LOCAL hnsw.max_scan_tuples = 20000");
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
