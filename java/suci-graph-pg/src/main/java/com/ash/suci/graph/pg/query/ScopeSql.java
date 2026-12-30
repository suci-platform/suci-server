// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.query;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.persistence.ReaderSql;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The scope as SQL: the body of the {@code scope} CTE (the graph ids a query may read) and the transaction-time condition every quad alias
 * carries. Each query computes its scope once ({@code MATERIALIZED}); every quad alias is then restricted to it, so no join, OPTIONAL or
 * UNION branch can reach a graph outside it.
 *
 * <p>Values are written into the SQL text, never concatenated from user input: Call Numbers are ltree labels (letters, digits and
 * underscores), instants are ISO-8601, IRIs are quoted with {@link #quote}.
 */
public final class ScopeSql {

    private ScopeSql() {
    }

    /** The instant statements are read as of: the scope's known time ({@code Subtrees}) or its as-of time ({@code Graphs}). */
    public static Instant knownAt(GraphScope scope) {
        return switch (scope.rule()) {
            case GraphScope.Rule.Subtrees s -> s.knownAt();
            case GraphScope.Rule.Graphs g -> scope.asOf();
        };
    }

    /**
     * The scope CTE's query: {@code graph_id} of each readable graph, and with {@code gterm} the term id of its IRI (only when the query
     * binds a graph to a variable).
     */
    public static String cte(GraphScope scope, boolean gterm) {
        String cols = "g.graph_id" + (gterm ? ", " + GTERM + " AS gterm" : "");
        return switch (scope.rule()) {
            // naming a graph is not a way round publication: a named Edition graph is read only while it is the reader's Edition
            case GraphScope.Rule.Graphs gs -> "SELECT " + cols + " FROM rdf_graphs g WHERE g.dropped_at IS NULL AND g.iri IN ("
                    + gs.graphs().stream().map(Term.Iri::value).sorted().map(ScopeSql::quote).collect(Collectors.joining(", ")) + ")"
                    + " AND " + published(scope.asOf(), scope.asOf());
            case GraphScope.Rule.Subtrees s when s.shelf() != null -> shelf(s, cols);
            case GraphScope.Rule.Subtrees s -> "SELECT " + cols + " FROM rdf_graphs g WHERE g.dropped_at IS NULL AND (" + under(s.allowed()) + ")"
                    + (s.denied().isEmpty() ? "" : " AND NOT (" + under(s.denied()) + ")")
                    + " AND " + selectors(s)
                    + " AND " + published(s.validAt(), s.knownAt());
        };
    }

    /**
     * A Shelf scope (Sprint 13, Tier C): the graphs of the member Editions the reader sees, read from the members' side. The membership
     * query ({@code MembershipSql.cards}) starts from the reader's own index ranges, and each member card reaches its graphs by the card
     * index, so a hidden member, and a graph of a card that is not a member, is never read: its existence cannot show in the time. The
     * membership replaces the publication rule, as it already holds it (the Edition the reader sees, or a pin they may read), and the
     * subtrees and the tier and KG selectors still apply beside it, so DOMAIN reference data (no card) is never admitted and the built-in
     * slices only when named.
     */
    private static String shelf(GraphScope.Rule.Subtrees s, String cols) {
        if (s.shelf().memberCards() == null) {
            return "SELECT " + cols + " FROM rdf_graphs g WHERE FALSE";
        }
        return "SELECT " + cols + " FROM (SELECT DISTINCT shelf_m.card_id FROM (" + s.shelf().memberCards() + ") shelf_m) shelf_c "
                + "JOIN rdf_graphs g ON g.card_id = shelf_c.card_id WHERE g.dropped_at IS NULL AND (" + under(s.allowed()) + ")"
                + (s.denied().isEmpty() ? "" : " AND NOT (" + under(s.denied()) + ")")
                + " AND " + selectors(s);
    }

    /**
     * The scope's condition on graph alias {@code g} at the statement's own {@code now()}: the subtrees, the selectors and the publication
     * rule of {@link #cte}, with the reader's times replaced by {@code now()}. The Graph Lens's confirm step (Sprint 10, §4) checks the
     * graphs an answer used with it.
     */
    public static String admitsNow(GraphScope.Rule.Subtrees s) {
        if (s.shelf() != null) {
            // the Lens never takes a Shelf scope (S13: they fall back to SQL), so nothing it confirms can be checked against one
            throw new IllegalArgumentException("a Shelf scope is not confirmed by the Graph Lens");
        }
        if (s.allowed().isEmpty()) {
            return "false";
        }
        return "g.dropped_at IS NULL AND (" + under(s.allowed()) + ")" + (s.denied().isEmpty() ? "" : " AND NOT (" + under(s.denied()) + ")")
                + " AND " + selectors(s) + " AND ((g.tier <> 'EDITION' AND g.card_id IS NULL) OR " + ReaderSql.publishedNow("g") + ")";
    }

    /**
     * The tier and Domain KG selectors of a subtree scope, as conditions beside the subtrees (never instead of them), so they only narrow.
     * A DOMAIN graph's KG is the one the database derived from its IRI ({@code kg_id}). The built-in slices (Tier 2's mentions, the facts,
     * Tier 3's output: DOMAIN graphs of no KG) are evidence read out of a document, not what a Domain KG states, so they are left out unless
     * named, as {@code urn:kg:mentions}, {@code urn:kg:facts} or {@code urn:kg:tier3} among the KGs (Sprint 10). A retired KG's slices stay
     * readable, through the Edition rule like any slice, and can still be selected by its IRI: they are history, what the KG held while it
     * was defined.
     */
    static String selectors(GraphScope.Rule.Subtrees s) {
        String tiers = "g.tier IN (" + s.tiers().stream().map(Enum::name).sorted().map(ScopeSql::quote).collect(Collectors.joining(", ")) + ")";
        if (s.kgs() == null) {
            return tiers + " AND (g.tier <> 'DOMAIN' OR g.kg_id IS NOT NULL)";
        }
        List<String> builtIn = s.kgs().stream().map(Term.Iri::value).filter(GraphScope.Rule.Subtrees.BUILT_IN::contains).sorted().toList();
        String slices = builtIn.isEmpty() ? "" : " OR (g.kg_id IS NULL AND ("
                + builtIn.stream().map(b -> "g.iri LIKE " + quote(b + "/%")).collect(Collectors.joining(" OR ")) + "))";
        return tiers + " AND (g.tier <> 'DOMAIN' OR g.kg_id IN (SELECT k.kg_id FROM domain_kgs k WHERE k.iri IN ("
                + s.kgs().stream().map(Term.Iri::value).sorted().map(ScopeSql::quote).collect(Collectors.joining(", ")) + "))" + slices + ")";
    }

    /**
     * The publication rule for graph alias {@code g}: a graph tied to a card (an Edition graph, and a domain slice taken from an Edition) is
     * read only while that card is the Edition a reader sees of its document, at {@code validAt} as known at {@code knownAt}, and is still
     * readable now (S14 §5, the Time Machine: an Edition quarantined or shredded since is hidden at every instant). An Edition graph that has
     * lost its card is never read.
     */
    static String published(Instant validAt, Instant knownAt) {
        return "((g.tier <> 'EDITION' AND g.card_id IS NULL) OR " + ReaderSql.publishedAsOf("g", validAt, knownAt) + ")";
    }

    /**
     * A FROM item that reads {@code rdf_quads} graph by graph from the scope (Sprint 10, scope first): for each graph id {@code driver}
     * gives, one index range of that graph, through a fence ({@code OFFSET 0}) the planner cannot open. So a statement is never looked up by
     * a term first and filtered by the scope after: a term used only in graphs the reader cannot see costs nothing to look up, and the
     * work is the same as for a term that does not exist. The item's alias {@code q} has columns {@code g, s, p, o}; {@code conds} are
     * further conditions on {@code q} (constants, or columns of FROM items before this one), read inside the fence.
     *
     * @param driver {@code scope}, or a subquery of it (one named graph)
     */
    public static String scoped(String q, String driver, List<String> conds, Instant knownAt) {
        String sc = q + "_sc";
        StringBuilder w = new StringBuilder(q + ".g = " + sc + ".graph_id AND " + current(q, knownAt));
        conds.forEach(c -> w.append(" AND ").append(c));
        return driver + " " + sc + " CROSS JOIN LATERAL (SELECT " + q + ".g, " + q + ".s, " + q + ".p, " + q + ".o FROM rdf_quads " + q + " WHERE " + w
                + " OFFSET 0) " + q;
    }

    /**
     * A term id the planner cannot see into: an InitPlan, so the plan is estimated from the column's average, not from how often that id
     * occurs. Otherwise a constant used 50,000 times in a graph outside the scope sizes the plan (a hash table, a join order) differently
     * from one that does not exist, and the difference shows in EXPLAIN and in the time (the S9 timing probe).
     */
    public static String blind(long termId) {
        return "(SELECT " + termId + "::bigint)";
    }

    /** The scope narrowed to one graph id (a named graph): empty when the scope does not have it. */
    static String oneGraph(long gid) {
        return "(SELECT * FROM scope WHERE graph_id = " + gid + ")";
    }

    /** The statements of quad alias {@code q} current at {@code knownAt}. */
    public static String current(String q, Instant knownAt) {
        String k = ts(knownAt);
        return q + ".tx_from <= " + k + " AND (" + q + ".tx_to IS NULL OR " + q + ".tx_to > " + k + ")";
    }

    private static String under(List<CallNumber> nodes) {
        return nodes.stream().map(n -> "g.ltree_path <@ " + quote(n.ltree()) + "::ltree").sorted().collect(Collectors.joining(" OR "));
    }

    static String ts(Instant t) {
        return ReaderSql.ts(t);
    }

    /** A SQL string literal (standard_conforming_strings is on: a quote is doubled, a backslash is an ordinary character). */
    public static String quote(String s) {
        if (s.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("a NUL character cannot be stored");
        }
        return "'" + s.replace("'", "''") + "'";
    }

    /** The canonical bytes of an IRI held in column g.iri, as {@code TermIds.canonical} writes them. */
    static final String CANONICAL_IRI = "('\\x01'::bytea || int4send(octet_length(convert_to(g.iri, 'UTF8'))) || convert_to(g.iri, 'UTF8') "
            + "|| '\\x0000000000000000'::bytea)";

    /** The computed term id of a graph's IRI (the first 63 bits of its SHA-256), as {@code TermIds.id}. */
    static final String COMPUTED_IRI_ID = "(('x' || substr(encode(sha256(" + CANONICAL_IRI + "), 'hex'), 1, 16))::bit(64) >> 1)::bigint";

    /** The term id of a graph's IRI: found by hash (the authority; a collision has another id), else as computed. */
    static final String GTERM = "COALESCE((SELECT t.term_id FROM rdf_terms t WHERE t.term_hash = substr(sha256(" + CANONICAL_IRI + "), 1, 16)), "
            + COMPUTED_IRI_ID + ")";
}
