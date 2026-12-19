// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.graph;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;

/**
 * Canonical N-Quads lines (RDF 1.1 canonical N-Triples term forms: {@code xsd:string} implicit, only the escapes the grammar requires),
 * so sorting the lines orders a graph the same way on every node.
 */
public final class NQuads {

    private NQuads() {
    }

    /** One quad as its N-Quads line, without the newline. */
    public static String line(Quad q) {
        return term(q.subject()) + " " + term(q.predicate()) + " " + term(q.object()) + " " + term(q.graph()) + " .";
    }

    static String term(Term t) {
        return switch (t) {
            case Term.Iri i -> "<" + i.value() + ">";
            case Term.BlankNode b -> "_:" + b.label();
            case Term.Literal l -> {
                String s = "\"" + escape(l.lexical()) + "\"";
                if (l.lang() != null) {
                    yield s + "@" + l.lang();
                }
                yield l.datatype().equals(Term.Literal.XSD_STRING) ? s : s + "^^<" + l.datatype().value() + ">";
            }
            case Term.QuotedTriple q -> "<< " + term(q.subject()) + " " + term(q.predicate()) + " " + term(q.object()) + " >>";
        };
    }

    private static String escape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                default -> b.append(c);
            }
        }
        return b.toString();
    }
}
