// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.Term;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * What one query may see: the named graphs that are <b>both</b> permitted by the reader's Library Card <b>and</b> visible at the
 * query's {@code asOf} time. Sūci decides it from the Card Catalog (ACL history and Edition events, both bitemporal), so every provider
 * gets access control and the Time Machine the same way: by restricting each pattern to the scope. No provider decides access.
 *
 * <p>The scope is a {@link Rule}: either the graphs themselves ({@link Rule.Graphs}), or the Directory subtrees they live under
 * ({@link Rule.Subtrees}). The PostgreSQL provider applies {@code Subtrees} inside the query; for any other provider Sūci expands it into
 * {@code Graphs} first (capped by {@code maxScopeGraphs}), so a provider that does not declare subtree support only ever sees graphs.
 *
 * <p>A scope always restricts something: a null or empty rule is refused with {@link GraphException.Kind#UNSCOPED} when the scope is made,
 * and a provider refuses a null scope with {@link #require}. A reader who may see nothing gets no query at all, never an open one.
 *
 * <p>{@code token} names the same scope for a provider that caches it (a temporary table in PostgreSQL); the rule itself is authoritative.
 */
public record GraphScope(Rule rule, Instant asOf, String principal, String token) {

    /** What the scope admits. */
    public sealed interface Rule {

        /** Exactly these named graphs. */
        record Graphs(Set<Term.Iri> graphs) implements Rule {
            public Graphs {
                if (graphs == null || graphs.isEmpty()) {
                    throw unscoped("a graph scope names at least one graph");
                }
                graphs = Set.copyOf(graphs);
            }
        }

        /**
         * The graphs of the Directory subtrees in {@code allowed} and not in {@code denied} (a deny wins), with Edition graphs only for
         * the Edition a reader sees ({@code reader_edition} at {@code validAt}, as known at {@code knownAt}), and statements as they were
         * at {@code knownAt}.
         */
        record Subtrees(List<CallNumber> allowed, List<CallNumber> denied, Instant validAt, Instant knownAt) implements Rule {
            public Subtrees {
                if (allowed == null || allowed.isEmpty()) {
                    throw unscoped("a subtree scope allows at least one subtree");
                }
                allowed = List.copyOf(allowed);
                denied = denied == null ? List.of() : List.copyOf(denied);
                if (validAt == null || knownAt == null) {
                    throw new IllegalArgumentException("a subtree scope has a valid time and a known time");
                }
            }
        }
    }

    public GraphScope {
        if (rule == null) {
            throw unscoped("a scope has a rule");
        }
        if (asOf == null || principal == null || principal.isBlank()) {
            throw new IllegalArgumentException("a scope has an as-of time and a principal");
        }
    }

    /** A scope of exactly these graphs (the form before Sprint 8). */
    public GraphScope(Set<Term.Iri> graphs, Instant asOf, String principal, String token) {
        this(new Rule.Graphs(graphs), asOf, principal, token);
    }

    /**
     * The graphs of a {@link Rule.Graphs} scope. A {@link Rule.Subtrees} scope has none until Sūci expands it: asking is refused with
     * {@link GraphException.Kind#UNSUPPORTED}, so a provider that does not handle subtrees cannot read one as "no restriction".
     */
    public Set<Term.Iri> graphs() {
        return switch (rule) {
            case Rule.Graphs g -> g.graphs();
            case Rule.Subtrees s -> throw new GraphException(GraphException.Kind.UNSUPPORTED, "a subtree scope must be expanded into graphs first");
        };
    }

    /** Never true: an empty scope cannot be made. Kept for callers written before Sprint 8. */
    public boolean isEmpty() {
        return false;
    }

    /** The scope itself, or {@link GraphException.Kind#UNSCOPED} when there is none: the first line of every read. */
    public static GraphScope require(GraphScope scope) {
        if (scope == null) {
            throw unscoped("no scope: refused");
        }
        return scope;
    }

    private static GraphException unscoped(String message) {
        return new GraphException(GraphException.Kind.UNSCOPED, message);
    }
}
