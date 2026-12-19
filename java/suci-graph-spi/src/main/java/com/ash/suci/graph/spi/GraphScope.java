// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Term;
import java.time.Instant;
import java.util.EnumSet;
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
         *
         * <p>Two selectors narrow it further, and only ever narrow: {@code tiers}, the kinds of graph admitted (EDITION and DOMAIN unless
         * named; SHELF graphs only when asked for), and {@code kgs}, when not null, the Domain KGs whose DOMAIN graphs are admitted
         * ({@code urn:kg:<slug>}; a DOMAIN graph of any other KG, or of none, is left out; graphs of other tiers are not affected). A
         * selector is applied as one more condition beside the subtrees, never instead of them, so naming a tier or a KG cannot reach a
         * graph the subtrees and the Edition rule leave out. An empty selector would admit nothing and is refused, as an empty scope is.
         *
         * <p>The built-in slices ({@link #BUILT_IN}: Tier 2's mentions, the facts, Tier 3's output) are DOMAIN graphs of no KG. They are
         * what was read out of a document, not what a KG states, so no scope admits them unless {@code kgs} names them (Sprint 10): with
         * {@code kgs} null a scope admits every Domain KG's slices and none of these.
         */
        record Subtrees(List<CallNumber> allowed, List<CallNumber> denied, Instant validAt, Instant knownAt, Set<GraphTier> tiers,
                Set<Term.Iri> kgs) implements Rule {

            /** The built-in slices, each selected only by naming it among the KGs: {@code urn:kg:mentions/<cardId>} and the like. */
            public static final Set<String> BUILT_IN = Set.of("urn:kg:mentions", "urn:kg:facts", "urn:kg:tier3");

            /** What a subtree scope admits unless told otherwise: Edition graphs and Domain KG slices (not the built-in slices). */
            public static final Set<GraphTier> DEFAULT_TIERS = Set.copyOf(EnumSet.of(GraphTier.EDITION, GraphTier.DOMAIN));

            public Subtrees {
                if (allowed == null || allowed.isEmpty()) {
                    throw unscoped("a subtree scope allows at least one subtree");
                }
                allowed = List.copyOf(allowed);
                denied = denied == null ? List.of() : List.copyOf(denied);
                if (validAt == null || knownAt == null) {
                    throw new IllegalArgumentException("a subtree scope has a valid time and a known time");
                }
                if (tiers == null) {
                    tiers = DEFAULT_TIERS;
                } else if (tiers.isEmpty()) {
                    throw unscoped("a subtree scope admits at least one tier");
                } else {
                    tiers = Set.copyOf(EnumSet.copyOf(tiers));
                }
                if (kgs != null) {
                    if (kgs.isEmpty()) {
                        throw unscoped("a Domain KG selector names at least one KG");
                    }
                    for (Term.Iri kg : kgs) {
                        if (!kg.value().startsWith("urn:kg:")) {
                            throw new IllegalArgumentException("a Domain KG is named urn:kg:<slug>");
                        }
                    }
                    kgs = Set.copyOf(kgs);
                }
            }

            /** The form before Sprint 9: Edition graphs and Domain KG slices of every KG. */
            public Subtrees(List<CallNumber> allowed, List<CallNumber> denied, Instant validAt, Instant knownAt) {
                this(allowed, denied, validAt, knownAt, null, null);
            }

            /** The same scope, narrowed to these tiers (intersected with the tiers it admits already). */
            public Subtrees narrowTiers(Set<GraphTier> only) {
                EnumSet<GraphTier> t = EnumSet.copyOf(tiers);
                t.retainAll(only);
                return new Subtrees(allowed, denied, validAt, knownAt, t, kgs);
            }

            /** The same scope, narrowed to these Domain KGs (intersected with the KGs it admits already). */
            public Subtrees narrowKgs(Set<Term.Iri> only) {
                Set<Term.Iri> k = new java.util.HashSet<>(only);
                if (kgs != null) {
                    k.retainAll(kgs);
                }
                return new Subtrees(allowed, denied, validAt, knownAt, tiers, k);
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
