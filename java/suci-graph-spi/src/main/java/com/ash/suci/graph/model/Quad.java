// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.model;

/**
 * A statement in a named graph. Every quad is in a named graph, never the default graph: the graph name is what access rules,
 * the Time Machine and Edition provenance are attached to ({@code urn:dn:...} Edition graphs, {@code urn:kg:...} domain graphs,
 * {@code urn:focus:...} Shelf graphs).
 */
public record Quad(Term.Iri graph, Term subject, Term.Iri predicate, Term object) {
    public Quad {
        if (graph == null || subject == null || predicate == null || object == null) {
            throw new IllegalArgumentException("a quad has a graph, a subject, a predicate and an object");
        }
        if (subject instanceof Term.Literal) {
            throw new IllegalArgumentException("a literal cannot be a subject");
        }
    }
}
