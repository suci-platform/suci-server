// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import java.nio.charset.StandardCharsets;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Reads a remote SPARQL store. The server reads it only through its scoped reader, so every plan arrives rewritten to a scope of graphs; this
 * reader checks that again ({@link PlanToSparql} refuses a pattern with no graph or a graph outside the scope, and every query's dataset is
 * the scope alone), and refuses a subtree scope, which it must never be given.
 *
 * <p>Every call is one round trip, whatever the plan: a plan that the rewriter emptied (a hidden constant graph) is still sent, so it costs
 * what a graph that holds nothing costs. Limits: the caller's rows (asked as one row more, to tell a full answer from a cut one) and time
 * (capped by {@code query-timeout-ms}, enforced on the client); a query text over {@code max-request-bytes} or a scope over
 * {@code max-scope-graphs} is refused with {@link #TOO_MANY}. Thread-safe: no state of its own.
 */
final class SparqlReader implements GraphReader {

    /** The scope sentence: the same words the server says when it expands a scope beyond a store's limit. */
    static final String TOO_MANY = "Your scope covers too many graphs for this graph store; narrow it with under.";
    static final String OUT_OF_TIME = "The graph query took longer than its time limit.";
    /** Statements per page of {@link #graph}. */
    static final int PAGE = 10_000;

    private final SparqlSettings settings;
    private final SparqlHttp http;

    SparqlReader(SparqlSettings settings, SparqlHttp http) {
        this.settings = settings;
        this.http = http;
    }

    @Override
    public Solutions select(QueryPlan plan, GraphScope scope, QueryLimits limits) {
        Set<Term.Iri> graphs = graphs(scope);
        long cap = Math.min(Math.max(0, limits.maxRows()), Integer.MAX_VALUE - 1);   // rows are held in a list
        String text = sized(new PlanToSparql(graphs).select(plan, cap + 1));
        ResultsJson.Select answer;
        try {
            answer = read(() -> ResultsJson.select(http.query(text, time(limits))));
        } catch (SparqlHttp.OutOfTime e) {
            return new ListSolutions(List.of(), List.of(), Solutions.Truncation.TIME);
        }
        List<Map<String, Term>> rows = answer.rows();
        if (rows.size() > cap) {
            return new ListSolutions(answer.vars(), new ArrayList<>(rows.subList(0, (int) cap)), Solutions.Truncation.ROWS);
        }
        return new ListSolutions(answer.vars(), rows, null);
    }

    @Override
    public boolean ask(QueryPlan plan, GraphScope scope, QueryLimits limits) {
        Asked a = askBounded(plan, scope, limits);
        if (a.truncatedBy() == Solutions.Truncation.TIME) {
            // the SQLSTATE of a cancelled statement, which the server already reads as a query that ran out of time
            throw new GraphException(GraphException.Kind.UNAVAILABLE, OUT_OF_TIME, new SQLTimeoutException(OUT_OF_TIME, "57014"));
        }
        return a.yes();
    }

    @Override
    public Asked askBounded(QueryPlan plan, GraphScope scope, QueryLimits limits) {
        Set<Term.Iri> graphs = graphs(scope);
        String text = sized(new PlanToSparql(graphs).ask(plan));
        try {
            return new Asked(read(() -> ResultsJson.ask(http.query(text, time(limits)))), null);
        } catch (SparqlHttp.OutOfTime e) {
            return new Asked(false, Solutions.Truncation.TIME);
        }
    }

    /** A graph outside the scope streams nothing, exactly as a graph that does not exist; pages are read as the stream is consumed. */
    @Override
    public Stream<Quad> graph(Term.Iri graph, GraphScope scope) {
        Set<Term.Iri> graphs = graphs(scope);
        if (graph == null || !graphs.contains(graph)) {
            return Stream.empty();
        }
        Iterator<Quad> pages = new Iterator<>() {
            private long offset;
            private Iterator<Map<String, Term>> page = List.<Map<String, Term>>of().iterator();
            private boolean last;

            @Override
            public boolean hasNext() {
                while (!page.hasNext() && !last) {
                    String text = new PlanToSparql(Set.of(graph)).graph(graph, offset, PAGE);
                    List<Map<String, Term>> rows;
                    try {
                        rows = read(() -> ResultsJson.select(http.query(text, settings.queryTimeoutCap()))).rows();
                    } catch (SparqlHttp.OutOfTime e) {
                        throw new GraphException(GraphException.Kind.UNAVAILABLE, OUT_OF_TIME, new SQLTimeoutException(OUT_OF_TIME, "57014"));
                    }
                    last = rows.size() < PAGE;
                    offset += rows.size();
                    page = rows.iterator();
                }
                return page.hasNext();
            }

            @Override
            public Quad next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                Map<String, Term> r = page.next();
                if (!(r.get("p") instanceof Term.Iri p) || r.get("s") == null || r.get("o") == null || r.get("s") instanceof Term.Literal) {
                    throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store answered a statement Sūci cannot read.");
                }
                return new Quad(graph, r.get("s"), p, r.get("o"));
            }
        };
        return StreamSupport.stream(Spliterators.spliteratorUnknownSize(pages, Spliterator.ORDERED | Spliterator.NONNULL), false);
    }

    /** The scope's graphs; a subtree scope is refused by {@link GraphScope#graphs()}, so it is never read as "no restriction". */
    private Set<Term.Iri> graphs(GraphScope scope) {
        Set<Term.Iri> graphs = GraphScope.require(scope).graphs();
        if (graphs.size() > settings.maxScopeGraphs()) {
            throw new GraphException(GraphException.Kind.UNSUPPORTED, TOO_MANY);
        }
        return graphs;
    }

    private String sized(String text) {
        if (text.length() > settings.maxRequestBytes() || text.getBytes(StandardCharsets.UTF_8).length > settings.maxRequestBytes()) {
            throw new GraphException(GraphException.Kind.UNSUPPORTED, TOO_MANY);
        }
        return text;
    }

    private Duration time(QueryLimits limits) {
        Duration t = limits.timeout() == null || limits.timeout().isNegative() || limits.timeout().isZero() ? settings.queryTimeoutCap() : limits.timeout();
        return t.compareTo(settings.queryTimeoutCap()) > 0 ? settings.queryTimeoutCap() : t;
    }

    /** An answer that cannot be read is the store's fault; it is never quoted. */
    private static <T> T read(java.util.function.Supplier<T> s) {
        try {
            return s.get();
        } catch (ResultsJson.Malformed | IllegalArgumentException e) {
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store's answer could not be read.");
        }
    }

    /** The rows of an answer, held in memory (the row limit bounds them). */
    static final class ListSolutions implements Solutions {
        private final List<String> vars;
        private final Iterator<Map<String, Term>> rows;
        private final Truncation by;

        ListSolutions(List<String> vars, List<Map<String, Term>> rows, Truncation by) {
            this.vars = List.copyOf(vars);
            this.rows = rows.iterator();
            this.by = by;
        }

        @Override
        public List<String> vars() {
            return vars;
        }

        @Override
        public boolean truncated() {
            return by != null;
        }

        @Override
        public Truncation truncatedBy() {
            return by;
        }

        @Override
        public boolean hasNext() {
            return rows.hasNext();
        }

        @Override
        public Map<String, Term> next() {
            return rows.next();
        }

        @Override
        public void close() {
        }
    }
}
