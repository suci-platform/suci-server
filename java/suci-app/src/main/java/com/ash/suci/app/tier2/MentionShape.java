// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import java.util.List;
import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.shacl.ShaclValidator;
import org.apache.jena.shacl.Shapes;
import org.apache.jena.shacl.ValidationReport;
import org.apache.jena.sparql.graph.GraphFactory;

/**
 * {@code suci:MentionShape}: what a Tier 2 mention is, and nothing else. Closed, so a mention never carries an ontology class or a property
 * the model did not give it (mentions are evidence, not claims: the Edition's own graph says what the document states). It is built in; no
 * ontology Edition supplies it, and it is checked before the slice is written.
 */
public final class MentionShape {

    public static final String IRI = "urn:suci:vocab:MentionShape";
    private static final String SHACL = """
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix suci: <urn:suci:vocab:> .
            @prefix prov: <http://www.w3.org/ns/prov#> .
            suci:MentionShape a sh:NodeShape ;
              sh:targetClass suci:Mention ;
              sh:closed true ;
              sh:ignoredProperties ( rdf:type ) ;
              sh:property [ sh:path rdf:type ; sh:in ( suci:Mention ) ; sh:minCount 1 ; sh:maxCount 1 ] ;
              sh:property [ sh:path suci:label ; sh:datatype xsd:string ; sh:minCount 1 ; sh:maxCount 1 ; sh:minLength 1 ] ;
              sh:property [ sh:path suci:text ; sh:datatype xsd:string ; sh:minCount 1 ; sh:maxCount 1 ; sh:minLength 1 ] ;
              sh:property [ sh:path suci:span ; sh:datatype xsd:string ; sh:minCount 1 ; sh:maxCount 1 ; sh:pattern "^char=[0-9]+,[0-9]+$" ] ;
              sh:property [ sh:path suci:score ; sh:datatype xsd:decimal ; sh:minCount 1 ; sh:maxCount 1 ; sh:minInclusive 0 ; sh:maxInclusive 1 ] ;
              sh:property [ sh:path prov:wasGeneratedBy ; sh:nodeKind sh:IRI ; sh:minCount 1 ; sh:maxCount 1 ] .
            """;

    private static final Shapes SHAPES;

    static {
        Graph g = GraphFactory.createDefaultGraph();
        RDFParser.create().fromString(SHACL).lang(Lang.TURTLE).parse(g);
        SHAPES = Shapes.parse(g);
    }

    private MentionShape() {
    }

    /** The results of validating these quads (the mentions of one slice) against the shape; none: they conform. */
    public static List<String> violations(List<Quad> quads) {
        Graph data = GraphFactory.createDefaultGraph();
        for (Quad q : quads) {
            data.add(Triple.create(node(q.subject()), NodeFactory.createURI(q.predicate().value()), node(q.object())));
        }
        ValidationReport r = ShaclValidator.get().validate(SHAPES, data);
        return r.getEntries().stream().map(e -> e.focusNode() + " " + e.resultPath() + " " + e.message()).sorted().toList();
    }

    private static Node node(Term t) {
        return switch (t) {
            case Term.Iri i -> NodeFactory.createURI(i.value());
            case Term.Literal l -> NodeFactory.createLiteralDT(l.lexical(), TypeMapper.getInstance().getSafeTypeByName(l.datatype().value()));
            default -> throw new IllegalArgumentException("a mention has IRIs and plain literals only");
        };
    }
}
