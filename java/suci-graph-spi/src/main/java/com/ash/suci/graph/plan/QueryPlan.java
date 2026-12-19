// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.plan;

import com.ash.suci.graph.model.Term;
import java.util.List;
import java.util.Map;

/**
 * A graph query in Sūci's algebra: SPARQL 1.1 algebra, the shape providers receive. Queries arrive as SPARQL text (Reading Room,
 * MCP, API) and are parsed once, centrally, into this form; then the <b>scope rewriter</b> restricts every pattern and every property-path
 * step to the caller's {@code GraphScope}. Only then does a provider see the plan: PostgreSQL compiles it to SQL, a SPARQL store
 * (Neptune, GraphDB, Oxigraph, ...) serialises it back to SPARQL. So access control and the Time Machine never depend on a provider.
 *
 * <p>Plans are immutable trees. A position in a pattern is a {@link Expr.Var} or a {@link Expr.Const}.
 */
public sealed interface QueryPlan {

    /**
     * The graph of a pattern written outside any {@code GRAPH} clause: the union of the graphs in the scope, as a set of triples (a triple
     * held by two graphs in scope matches once). It is a marker, never stored: no graph has this IRI.
     */
    Expr.Const DEFAULT_GRAPH = new Expr.Const(new Term.Iri("urn:suci:graph:default"));

    /** One triple pattern. {@code graph} is null until the scope rewriter fills it; a provider refuses a pattern without one. */
    record Pattern(Expr graph, Expr subject, Expr predicate, Expr object) implements QueryPlan {
    }

    /** A property path between two positions ({@code :a :knows+ ?b}); each step is scoped like a pattern. */
    record PathPattern(Expr graph, Expr subject, Path path, Expr object) implements QueryPlan {
    }

    record Join(QueryPlan left, QueryPlan right) implements QueryPlan {
    }

    /** OPTIONAL, with its filter. */
    record LeftJoin(QueryPlan left, QueryPlan right, Expr filter) implements QueryPlan {
    }

    record Union(QueryPlan left, QueryPlan right) implements QueryPlan {
    }

    record Minus(QueryPlan left, QueryPlan right) implements QueryPlan {
    }

    record Filter(Expr condition, QueryPlan input) implements QueryPlan {
    }

    /** BIND. */
    record Extend(QueryPlan input, String var, Expr expr) implements QueryPlan {
    }

    /** VALUES: inline rows; a null cell is UNDEF. */
    record Values(List<String> vars, List<List<Term>> rows) implements QueryPlan {
        public Values {
            vars = List.copyOf(vars);
            rows = rows.stream().map(r -> java.util.Collections.unmodifiableList(new java.util.ArrayList<>(r))).toList();
        }
    }

    /** GROUP BY with aggregates ({@code var -> COUNT(DISTINCT ?x)} as a {@link Expr.Call}). */
    record Group(QueryPlan input, List<Expr> keys, Map<String, Expr> aggregates) implements QueryPlan {
    }

    record Project(QueryPlan input, List<String> vars) implements QueryPlan {
    }

    record Distinct(QueryPlan input) implements QueryPlan {
    }

    record OrderBy(QueryPlan input, List<Expr> keys, List<Boolean> ascending) implements QueryPlan {
    }

    /** LIMIT and OFFSET; a provider must also honour the caller's row limit in {@code QueryLimits}. */
    record Slice(QueryPlan input, long offset, long limit) implements QueryPlan {
    }

    /** A SPARQL property path. */
    sealed interface Path {
        record Link(Term.Iri predicate) implements Path { }
        record Inverse(Path path) implements Path { }
        record Sequence(Path first, Path second) implements Path { }
        record Alternative(Path left, Path right) implements Path { }
        /** {@code *} is min 0, {@code +} is min 1, {@code ?} is min 0 max 1; max -1 is unbounded. */
        record Repeat(Path path, int min, int max) implements Path { }
        record NegatedSet(List<Term.Iri> predicates, List<Term.Iri> inverse) implements Path { }
    }
}
