// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphWriter;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Applies the graph outbox to a remote SPARQL store: each batch is <b>one</b> SPARQL update request, which a SPARQL store runs as one
 * transaction (Fuseki, Neptune), so a batch is applied all or none.
 *
 * <p><b>Fencing.</b> The store keeps its own position and the newest fencing token in a bookkeeping graph ({@link #STATE}) no scope ever
 * names. The request's first operation takes the token only if it is not older than the one recorded; every later operation, the position
 * included, runs only while the recorded token is this writer's (a condition in each operation's WHERE). So a paused former holder of the
 * {@code graph-writer} lease changes nothing, and is told so ({@code FENCED}) when it reads the state back.
 *
 * <p><b>Once.</b> A batch the store's position already covers is skipped. A batch that overlaps it (a successor resuming from the
 * catalogue's position, behind the store's) is cut by the relay at the store's position before it is sent (GraphOutboxRelay asks
 * {@link SparqlStore#position()}), so no change is applied twice: inserting a blank node twice would make two, and a shredded Edition's
 * statements would come back until the DropGraph ran again. A shred's DropGraph is an update the store's position then covers, so a shred is confirmed when the position is at or past
 * it.
 *
 * <p><b>Blank nodes.</b> A SPARQL update cannot name a blank node the store holds. A change inserts its blank nodes fresh (one label, one
 * node, within the change); retiring a statement on a blank node retires it on every blank node of that graph with the same predicate and
 * object. Stated in LIMITS. Thread-safe: no state of its own (the state is in the store).
 */
final class SparqlWriter implements GraphWriter {

    /** The bookkeeping graph: the store's position and the newest fencing token. Never in a scope (no catalogue row names it). */
    static final String STATE = "urn:suci:store:state";
    static final String SELF = "urn:suci:store";
    static final String POSITION = "urn:suci:store:position";
    static final String FENCE = "urn:suci:store:fence";

    private final SparqlSettings settings;
    private final SparqlHttp http;

    SparqlWriter(SparqlSettings settings, SparqlHttp http) {
        this.settings = settings;
        this.http = http;
    }

    /** The store's position and fencing token. */
    record State(long position, long fence) {
    }

    @Override
    public GraphPosition apply(List<GraphChange> changes, GraphPosition upTo, long fencingToken) {
        if (changes == null || upTo == null) {
            throw new GraphException(GraphException.Kind.INVALID, "A batch of graph changes has its changes and the position they reach.");
        }
        State before = state();
        if (before.fence() > fencingToken) {
            throw fenced();
        }
        if (upTo.value() <= before.position()) {
            return new GraphPosition(before.position());       // already applied: the store's position covers it
        }
        String request = update(changes, upTo.value(), fencingToken);
        try {
            http.update(request, settings.writeTimeout());
        } catch (SparqlHttp.OutOfTime e) {
            // the store may still apply it: the next batch reads the position first and skips what it covers
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store did not apply the changes in time.");
        }
        State after = state();
        if (after.fence() != fencingToken) {
            throw fenced();
        }
        if (after.position() < upTo.value()) {
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store did not record the changes' position.");
        }
        return new GraphPosition(after.position());
    }

    /** The state as the store holds it; zero for a store never written. */
    State state() {
        String q = "SELECT ?p ?f WHERE { OPTIONAL { GRAPH <" + STATE + "> { <" + SELF + "> <" + POSITION + "> ?p } } OPTIONAL { GRAPH <" + STATE
                + "> { <" + SELF + "> <" + FENCE + "> ?f } } }";
        ResultsJson.Select s;
        try {
            s = ResultsJson.select(http.query(q, settings.queryTimeoutCap()));
        } catch (ResultsJson.Malformed | IllegalArgumentException e) {
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store's position could not be read.");
        } catch (SparqlHttp.OutOfTime e) {
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store's position could not be read in time.");
        }
        if (s.rows().size() != 1) {
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store holds its position more than once.");
        }
        Map<String, Term> row = s.rows().getFirst();
        return new State(number(row.get("p")), number(row.get("f")));
    }

    private static long number(Term t) {
        if (t == null) {
            return 0;
        }
        if (t instanceof Term.Literal l) {
            try {
                return Long.parseLong(l.lexical().trim());
            } catch (NumberFormatException e) {
                // the sentence below
            }
        }
        throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store's position is not a number.");
    }

    /** The batch as one update request; see the class comment for the conditions. */
    static String update(List<GraphChange> changes, long upTo, long token) {
        String state = "<" + STATE + ">";
        String self = "<" + SELF + ">";
        String fence = "<" + FENCE + ">";
        String held = "GRAPH " + state + " { " + self + " " + fence + " " + token + " }";
        StringBuilder u = new StringBuilder();
        u.append("DELETE { GRAPH ").append(state).append(" { ").append(self).append(' ').append(fence).append(" ?f } }\n")
                .append("INSERT { ").append(held).append(" }\n")
                .append("WHERE { OPTIONAL { GRAPH ").append(state).append(" { ").append(self).append(' ').append(fence).append(" ?f } } ")
                .append("FILTER(!bound(?f) || ?f <= ").append(token).append(") }");
        for (GraphChange c : changes) {
            switch (c) {
                case GraphChange.CreateGraph g -> insert(u, g.quads(), held);
                case GraphChange.AddQuads a -> insert(u, a.quads(), held);
                case GraphChange.RemoveQuads r -> remove(u, r.quads(), held);
                case GraphChange.DropGraph d -> {
                    checkNotState(d.graph());
                    u.append(" ;\nDELETE { GRAPH ").append(PlanToSparql.iri(d.graph().value())).append(" { ?s ?p ?o } }\nWHERE { ")
                            .append(held).append(" GRAPH ").append(PlanToSparql.iri(d.graph().value())).append(" { ?s ?p ?o } }");
                }
            }
        }
        u.append(" ;\nDELETE { GRAPH ").append(state).append(" { ").append(self).append(" <").append(POSITION).append("> ?p } }\n")
                .append("INSERT { GRAPH ").append(state).append(" { ").append(self).append(" <").append(POSITION).append("> ").append(upTo).append(" } }\n")
                .append("WHERE { ").append(held).append(" OPTIONAL { GRAPH ").append(state).append(" { ").append(self).append(" <").append(POSITION)
                .append("> ?p } } FILTER(!bound(?p) || ?p < ").append(upTo).append(") }");
        return u.toString();
    }

    private static void insert(StringBuilder u, List<Quad> quads, String held) {
        if (quads.isEmpty()) {
            return;
        }
        u.append(" ;\nINSERT {");
        int n = 0;
        for (Map.Entry<Term.Iri, List<Quad>> g : byGraph(quads).entrySet()) {
            String scopeOfBlanks = "g" + n++ + "b";
            checkNotState(g.getKey());
            u.append(" GRAPH ").append(PlanToSparql.iri(g.getKey().value())).append(" {");
            for (Quad q : g.getValue()) {
                u.append(' ').append(node(q.subject(), scopeOfBlanks)).append(' ').append(PlanToSparql.iri(q.predicate().value())).append(' ')
                        .append(node(q.object(), scopeOfBlanks))
                        .append(" .");
            }
            u.append(" }");
        }
        u.append(" }\nWHERE { ").append(held).append(" }");
    }

    private static void remove(StringBuilder u, List<Quad> quads, String held) {
        for (Map.Entry<Term.Iri, List<Quad>> g : byGraph(quads).entrySet()) {
            checkNotState(g.getKey());
            String graph = PlanToSparql.iri(g.getKey().value());
            StringBuilder ground = new StringBuilder();
            for (Quad q : g.getValue()) {
                boolean blank = q.subject() instanceof Term.BlankNode || q.object() instanceof Term.BlankNode;
                String triple = position(q.subject(), "?bs") + " " + PlanToSparql.iri(q.predicate().value()) + " " + position(q.object(), "?bo");
                if (!blank) {
                    ground.append(' ').append(triple).append(" .");
                    continue;
                }
                // a blank node the store holds cannot be named: the statement is retired on every blank node that matches it
                StringBuilder filter = new StringBuilder();
                if (q.subject() instanceof Term.BlankNode) {
                    filter.append("isBlank(?bs)");
                }
                if (q.object() instanceof Term.BlankNode) {
                    filter.append(filter.isEmpty() ? "" : " && ").append("isBlank(?bo)");
                }
                u.append(" ;\nDELETE { GRAPH ").append(graph).append(" { ").append(triple).append(" } }\nWHERE { ").append(held).append(" GRAPH ")
                        .append(graph).append(" { ").append(triple).append(" FILTER(").append(filter).append(") } }");
            }
            if (!ground.isEmpty()) {
                u.append(" ;\nDELETE { GRAPH ").append(graph).append(" {").append(ground).append(" } }\nWHERE { ").append(held).append(" }");
            }
        }
    }

    private static String position(Term t, String blankVar) {
        return t instanceof Term.BlankNode ? blankVar : PlanToSparql.term(t);
    }

    /** A term in an insert template: a blank node keeps its label within its graph (one label, one fresh node, in this operation). */
    private static String node(Term t, String graphPrefix) {
        if (t instanceof Term.BlankNode b) {
            return "_:" + graphPrefix + HexFormat.of().formatHex(b.label().getBytes(StandardCharsets.UTF_8));
        }
        return PlanToSparql.term(t);
    }

    private static Map<Term.Iri, List<Quad>> byGraph(List<Quad> quads) {
        Map<Term.Iri, List<Quad>> out = new LinkedHashMap<>();
        for (Quad q : quads) {
            out.computeIfAbsent(q.graph(), k -> new java.util.ArrayList<>()).add(q);
        }
        return out;
    }

    private static void checkNotState(Term.Iri g) {
        if (g == null || STATE.equals(g.value())) {
            throw new GraphException(GraphException.Kind.INVALID, "A change may not write the graph store's own bookkeeping graph.");
        }
    }

    private static GraphException fenced() {
        return new GraphException(GraphException.Kind.FENCED, "A newer holder of the graph-writer lease has written to the graph store.");
    }
}
