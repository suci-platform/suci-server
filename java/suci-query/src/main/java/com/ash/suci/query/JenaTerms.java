// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.query;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphException;
import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;

/** Jena nodes to Sūci terms and back. Jena stops here: providers and the rest of Sūci see only {@link Term}. */
public final class JenaTerms {

    private JenaTerms() {
    }

    /** The term of a concrete Jena node (not a variable). */
    public static Term term(Node n) {
        if (n.isURI()) {
            return new Term.Iri(n.getURI());
        }
        if (n.isBlank()) {
            return new Term.BlankNode(n.getBlankNodeLabel());
        }
        if (n.isLiteral()) {
            if (n.getLiteralBaseDirection() != null) {
                throw new GraphException(GraphException.Kind.UNSUPPORTED, "a literal with a text direction is not supported");
            }
            String lang = n.getLiteralLanguage();
            Term.Iri dt = new Term.Iri(n.getLiteralDatatypeURI());
            return new Term.Literal(n.getLiteralLexicalForm(), dt, lang == null || lang.isEmpty() ? null : lang);
        }
        if (n.isTripleTerm()) {
            Triple t = n.getTriple();
            Term p = term(t.getPredicate());
            if (!(p instanceof Term.Iri pi)) {
                throw new GraphException(GraphException.Kind.INVALID, "a quoted triple's predicate is an IRI");
            }
            return new Term.QuotedTriple(term(t.getSubject()), pi, term(t.getObject()));
        }
        throw new GraphException(GraphException.Kind.INVALID, "not a concrete RDF term: " + n);
    }

    /** The Jena node of a term. */
    public static Node node(Term t) {
        return switch (t) {
            case Term.Iri i -> NodeFactory.createURI(i.value());
            case Term.BlankNode b -> NodeFactory.createBlankNode(b.label());
            case Term.Literal l -> l.lang() != null ? NodeFactory.createLiteralLang(l.lexical(), l.lang())
                    : NodeFactory.createLiteralDT(l.lexical(), TypeMapper.getInstance().getSafeTypeByName(l.datatype().value()));
            case Term.QuotedTriple q -> NodeFactory.createTripleTerm(node(q.subject()), node(q.predicate()), node(q.object()));
        };
    }
}
