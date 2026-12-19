// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.facts;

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
 * {@code suci:FactShape}: what a quantity in a facts slice is, and nothing else (Sprint 10). Closed, so a fact never carries a class or a
 * property beyond these; a unit or a currency, never both; an operator from the fixed list; a value range only with {@code between}. Built
 * in, like {@code suci:MentionShape}, and checked before the slice is written.
 */
public final class FactShape {

    public static final String IRI = "urn:suci:vocab:FactShape";
    private static final String SHACL = """
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
            @prefix suci: <urn:suci:vocab:> .
            @prefix prov: <http://www.w3.org/ns/prov#> .
            @prefix qudt: <http://qudt.org/schema/qudt/> .
            suci:FactShape a sh:NodeShape ;
              sh:targetClass suci:Quantity ;
              sh:closed true ;
              sh:ignoredProperties ( rdf:type ) ;
              sh:property [ sh:path rdf:type ; sh:in ( suci:Quantity ) ; sh:minCount 1 ; sh:maxCount 1 ] ;
              sh:property [ sh:path suci:kind ; sh:datatype xsd:string ; sh:minCount 1 ; sh:maxCount 1 ;
                            sh:in ( "AMOUNT" "RATIO" "PERCENT" "THRESHOLD" "LIMIT" "DATE" "DURATION" "COUNT" "QUANTITY" ) ] ;
              sh:property [ sh:path suci:op ; sh:datatype xsd:string ; sh:minCount 1 ; sh:maxCount 1 ;
                            sh:in ( "=" "<" "<=" ">" ">=" "between" "approx" ) ] ;
              sh:property [ sh:path qudt:numericValue ; sh:datatype xsd:decimal ; sh:maxCount 1 ] ;
              sh:property [ sh:path suci:valueHi ; sh:datatype xsd:decimal ; sh:maxCount 1 ] ;
              sh:property [ sh:path suci:valueText ; sh:datatype xsd:string ; sh:minCount 1 ; sh:maxCount 1 ; sh:minLength 1 ] ;
              sh:property [ sh:path suci:valueDate ; sh:datatype xsd:date ; sh:maxCount 1 ] ;
              sh:property [ sh:path suci:unitUcum ; sh:datatype xsd:string ; sh:maxCount 1 ; sh:minLength 1 ] ;
              sh:property [ sh:path suci:currency ; sh:datatype xsd:string ; sh:maxCount 1 ; sh:pattern "^[A-Z]{3}$" ] ;
              sh:property [ sh:path suci:concept ; sh:nodeKind sh:IRI ; sh:maxCount 1 ] ;
              sh:property [ sh:path suci:subject ; sh:nodeKind sh:IRI ; sh:maxCount 1 ] ;
              sh:property [ sh:path suci:asOf ; sh:datatype xsd:date ; sh:maxCount 1 ] ;
              sh:property [ sh:path suci:asOfBasis ; sh:datatype xsd:string ; sh:maxCount 1 ; sh:in ( "DOCUMENT" "EDITION_EFFECTIVE" ) ] ;
              sh:property [ sh:path suci:span ; sh:datatype xsd:string ; sh:minCount 1 ; sh:maxCount 1 ; sh:pattern "^char=[0-9]+,[0-9]+$" ] ;
              sh:property [ sh:path suci:table ; sh:datatype xsd:string ; sh:maxCount 1 ; sh:pattern "^t=[0-9]+,r=[0-9]+,c=[0-9]+$" ] ;
              sh:property [ sh:path prov:wasGeneratedBy ; sh:nodeKind sh:IRI ; sh:minCount 1 ; sh:maxCount 1 ] ;
              sh:property [ sh:path prov:wasDerivedFrom ; sh:nodeKind sh:IRI ; sh:minCount 1 ; sh:maxCount 1 ] ;
              sh:not [ sh:and ( [ sh:path suci:unitUcum ; sh:minCount 1 ] [ sh:path suci:currency ; sh:minCount 1 ] ) ] ;
              sh:or ( [ sh:path suci:op ; sh:hasValue "between" ; sh:minCount 1 ]
                      [ sh:path suci:valueHi ; sh:maxCount 0 ] ) ;
              sh:or ( [ sh:path suci:op ; sh:in ( "=" "<" "<=" ">" ">=" "approx" ) ]
                      [ sh:path suci:valueHi ; sh:minCount 1 ] ) .
            """;

    private static final Shapes SHAPES;

    static {
        Graph g = GraphFactory.createDefaultGraph();
        RDFParser.create().fromString(SHACL).lang(Lang.TURTLE).parse(g);
        SHAPES = Shapes.parse(g);
    }

    private FactShape() {
    }

    /** The results of validating these quads (the facts of one slice) against the shape; none: they conform. */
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
            default -> throw new IllegalArgumentException("a fact has IRIs and plain literals only");
        };
    }
}
