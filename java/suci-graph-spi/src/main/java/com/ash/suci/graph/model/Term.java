// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.model;

import java.util.Objects;

/**
 * An RDF 1.1 term (with RDF-star quoted triples). The one data model of every graph provider: the graph is RDF whatever stores it,
 * so ontologies (OWL), shapes (SHACL) and provenance (PROV-O) mean the same on PostgreSQL, Neptune or any SPARQL store.
 */
public sealed interface Term permits Term.Iri, Term.BlankNode, Term.Literal, Term.QuotedTriple {

    /** An absolute IRI. */
    record Iri(String value) implements Term {
        public Iri {
            Objects.requireNonNull(value, "iri");
            if (value.isEmpty() || value.chars().anyMatch(c -> c <= ' ' || "<>\"{}|^`\\".indexOf(c) >= 0) || !value.contains(":")) {
                throw new IllegalArgumentException("not an absolute IRI: " + value);
            }
        }
    }

    /** A blank node, scoped to its named graph (providers keep the label unique per graph). */
    record BlankNode(String label) implements Term {
        public BlankNode {
            if (label == null || label.isEmpty()) {
                throw new IllegalArgumentException("blank node label is empty");
            }
        }
    }

    /** A literal: lexical form, datatype IRI, and a language tag only for rdf:langString. */
    record Literal(String lexical, Iri datatype, String lang) implements Term {
        public static final Iri XSD_STRING = new Iri("http://www.w3.org/2001/XMLSchema#string");
        public static final Iri LANG_STRING = new Iri("http://www.w3.org/1999/02/22-rdf-syntax-ns#langString");

        public Literal {
            Objects.requireNonNull(lexical, "lexical");
            Objects.requireNonNull(datatype, "datatype");
            if ((lang != null) != datatype.equals(LANG_STRING)) {
                throw new IllegalArgumentException("a language tag goes with rdf:langString and only with it");
            }
            lang = lang == null ? null : lang.toLowerCase(java.util.Locale.ROOT);
        }

        public static Literal of(String s) {
            return new Literal(s, XSD_STRING, null);
        }
    }

    /** RDF-star: a triple used as a term (e.g. to say which Edition and span asserted it). Optional per provider (capabilities). */
    record QuotedTriple(Term subject, Iri predicate, Term object) implements Term {
        public QuotedTriple {
            if (subject instanceof Literal) {
                throw new IllegalArgumentException("a literal cannot be a subject");
            }
        }
    }
}
