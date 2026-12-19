// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.graph.model.Term;
import java.util.LinkedHashMap;
import java.util.Map;

/** Terms as the W3C SPARQL 1.1 JSON results format writes them (with SPARQL-star's {@code triple} for a quoted triple). */
final class GraphJson {

    private GraphJson() {
    }

    static Map<String, Object> term(Term t) {
        Map<String, Object> m = new LinkedHashMap<>();
        switch (t) {
            case Term.Iri i -> {
                m.put("type", "uri");
                m.put("value", i.value());
            }
            case Term.BlankNode b -> {
                m.put("type", "bnode");
                m.put("value", b.label());
            }
            case Term.Literal l -> {
                m.put("type", "literal");
                m.put("value", l.lexical());
                if (l.lang() != null) {
                    m.put("xml:lang", l.lang());
                } else if (!Term.Literal.XSD_STRING.equals(l.datatype())) {
                    m.put("datatype", l.datatype().value());     // a simple literal carries no datatype in this format
                }
            }
            case Term.QuotedTriple q -> {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("subject", term(q.subject()));
                v.put("predicate", term(q.predicate()));
                v.put("object", term(q.object()));
                m.put("type", "triple");
                m.put("value", v);
            }
        }
        return m;
    }
}
