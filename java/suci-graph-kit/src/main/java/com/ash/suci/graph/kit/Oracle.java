// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.kit;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.Solutions;
import com.ash.suci.query.JenaTerms;
import com.ash.suci.query.SparqlParser;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.core.Var;
import org.apache.jena.sparql.engine.binding.Binding;
import org.apache.jena.sparql.exec.QueryExec;
import org.apache.jena.sparql.exec.RowSet;

/**
 * Jena in memory, the reference the provider is checked against. The dataset holds the in-scope graphs as named graphs, and their union
 * (a set of triples) as the default graph: what Sūci means by a pattern outside {@code GRAPH}.
 */
public final class Oracle {

    private final DatasetGraph dsg = DatasetGraphFactory.create();

    public Oracle(Collection<Quad> quads) {
        for (Quad q : quads) {
            Node g = JenaTerms.node(q.graph());
            Node s = JenaTerms.node(q.subject());
            Node p = JenaTerms.node(q.predicate());
            Node o = JenaTerms.node(q.object());
            dsg.add(g, s, p, o);
            dsg.getDefaultGraph().add(Triple.create(s, p, o));
        }
    }

    public List<Map<String, Term>> select(String sparql) {
        List<Map<String, Term>> out = new ArrayList<>();
        try (QueryExec qe = QueryExec.dataset(dsg).query(sparql).build()) {
            RowSet rs = qe.select();
            while (rs.hasNext()) {
                Binding b = rs.next();
                Map<String, Term> row = new TreeMap<>();
                for (Iterator<Var> it = b.vars(); it.hasNext(); ) {
                    Var v = it.next();
                    row.put(SparqlParser.var(v.getVarName()), JenaTerms.term(b.get(v)));
                }
                out.add(row);
            }
        }
        return out;
    }

    public boolean ask(String sparql) {
        try (QueryExec qe = QueryExec.dataset(dsg).query(sparql).build()) {
            return qe.ask();
        }
    }

    /** The quads of a TriG document. */
    public static List<Quad> trig(String text) {
        DatasetGraph d = RDFParser.fromString(text, Lang.TRIG).toDatasetGraph();
        List<Quad> out = new ArrayList<>();
        d.find().forEachRemaining(q -> out.add(new Quad((Term.Iri) JenaTerms.term(q.getGraph()), JenaTerms.term(q.getSubject()),
                (Term.Iri) JenaTerms.term(q.getPredicate()), JenaTerms.term(q.getObject()))));
        return out;
    }

    /** The rows of an answer, blank nodes made anonymous (labels are the store's own), each row's variables sorted. */
    public static List<Map<String, Term>> rows(Solutions s) {
        List<Map<String, Term>> out = new ArrayList<>();
        try (s) {
            while (s.hasNext()) {
                out.add(new TreeMap<>(s.next()));
            }
        }
        return out;
    }

    public static List<String> normal(List<Map<String, Term>> rows, boolean sorted) {
        List<String> out = new ArrayList<>();
        for (Map<String, Term> r : rows) {
            Map<String, String> m = new TreeMap<>();
            r.forEach((k, v) -> m.put(k, v instanceof Term.BlankNode ? "_:b" : v.toString()));
            out.add(m.toString());
        }
        if (sorted) {
            out.sort(Comparator.naturalOrder());
        }
        return out;
    }
}
