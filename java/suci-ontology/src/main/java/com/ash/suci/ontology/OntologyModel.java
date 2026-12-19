// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ontology;

import com.ash.suci.graph.model.Term;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.shacl.Shapes;
import org.apache.jena.sparql.graph.GraphFactory;
import org.apache.jena.sparql.util.graph.GraphList;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;

/**
 * One ontology Edition compiled for the Dock's gate: its classes and properties by local name (what front matter names), each property's
 * kind and datatype, its enumerations, the {@code rdfs:subClassOf} closure and the SHACL shapes. Immutable; an Edition never changes, so
 * one compiled model per {@code versionIri} serves every node for ever.
 */
public final class OntologyModel {

    /** How a front-matter value of a property becomes an RDF term. */
    public enum Kind {
        /** A literal of {@link Slot#datatype()}. */
        LITERAL,
        /** One of {@link Slot#members()}, by its text. */
        ENUM,
        /** A resource of class {@link Slot#rangeClass()}. */
        OBJECT
    }

    /** A property: its IRI, its kind, the datatype of a literal, the class of a resource, and an enumeration's members by their text. */
    public record Slot(String iri, Kind kind, String datatype, String rangeClass, Map<String, Term> members) {
    }

    private static final String LINKML = "https://w3id.org/linkml/";
    private static final String SH = "http://www.w3.org/ns/shacl#";

    private final String ontologyIri;
    private final String versionIri;
    private final Map<String, String> classes;                // local name -> IRI
    private final Map<String, Slot> slots;                    // local name -> slot
    private final Set<String> properties;                     // every property IRI declared
    private final List<Triple> subClassClosure;
    private final Shapes shapes;

    private OntologyModel(String ontologyIri, String versionIri, Map<String, String> classes, Map<String, Slot> slots, Set<String> properties,
            List<Triple> subClassClosure, Shapes shapes) {
        this.ontologyIri = ontologyIri;
        this.versionIri = versionIri;
        this.classes = classes;
        this.slots = slots;
        this.properties = properties;
        this.subClassClosure = subClassClosure;
        this.shapes = shapes;
    }

    /** Compiles an Edition's OWL and SHACL (Turtle). Refuses shapes beyond SHACL Core (see {@link OntologyBundle#coreOnly}). */
    public static OntologyModel compile(String ontologyIri, String versionIri, String owl, String shacl) {
        Graph o = parse(owl, versionIri);
        Graph s = parse(shacl, versionIri);
        OntologyBundle.coreOnly(s);

        Set<String> enums = new TreeSet<>(), enumValues = new TreeSet<>();
        Node pv = NodeFactory.createURI(LINKML + "permissible_values");
        o.find(Node.ANY, pv, Node.ANY).forEachRemaining(t -> {
            if (t.getSubject().isURI()) {
                enums.add(t.getSubject().getURI());
            }
            if (t.getObject().isURI()) {
                enumValues.add(t.getObject().getURI());
            }
        });
        o.find(Node.ANY, RDF.type.asNode(), NodeFactory.createURI(LINKML + "EnumDefinition")).forEachRemaining(t -> {
            if (t.getSubject().isURI()) {
                enums.add(t.getSubject().getURI());
            }
        });
        o.find(Node.ANY, RDF.type.asNode(), Node.ANY).forEachRemaining(t -> {
            if (t.getSubject().isURI() && t.getObject().isURI() && enums.contains(t.getObject().getURI())) {
                enumValues.add(t.getSubject().getURI());
            }
        });

        Set<String> classIris = new TreeSet<>();
        for (Node type : List.of(OWL2.Class.asNode(), RDFS.Class.asNode())) {
            o.find(Node.ANY, RDF.type.asNode(), type).forEachRemaining(t -> {
                if (t.getSubject().isURI()) {
                    classIris.add(t.getSubject().getURI());
                }
            });
        }
        classIris.removeAll(enums);
        classIris.removeAll(enumValues);
        Map<String, String> classes = new TreeMap<>();
        for (String c : classIris) {                                       // sorted: the first of two equal local names wins, always the same
            classes.putIfAbsent(localName(c), c);
        }

        Set<String> propIris = new TreeSet<>();
        for (Node type : List.of(OWL2.ObjectProperty.asNode(), OWL2.DatatypeProperty.asNode(), RDF.Property.asNode())) {
            o.find(Node.ANY, RDF.type.asNode(), type).forEachRemaining(t -> {
                if (t.getSubject().isURI()) {
                    propIris.add(t.getSubject().getURI());
                }
            });
        }
        Node path = NodeFactory.createURI(SH + "path");
        s.find(Node.ANY, path, Node.ANY).forEachRemaining(t -> {
            if (t.getObject().isURI()) {
                propIris.add(t.getObject().getURI());
            }
        });

        Map<String, Slot> slots = new TreeMap<>();
        for (String p : propIris) {
            slots.putIfAbsent(localName(p), slot(p, o, s, enums, classIris));
        }

        // the closure: every named class with every named class above it
        Map<String, Set<String>> direct = new TreeMap<>();
        o.find(Node.ANY, RDFS.subClassOf.asNode(), Node.ANY).forEachRemaining(t -> {
            if (t.getSubject().isURI() && t.getObject().isURI()) {
                direct.computeIfAbsent(t.getSubject().getURI(), k -> new TreeSet<>()).add(t.getObject().getURI());
            }
        });
        List<Triple> closure = new ArrayList<>();
        for (String c : classIris) {
            Set<String> above = new TreeSet<>();
            List<String> todo = new ArrayList<>(direct.getOrDefault(c, Set.of()));
            while (!todo.isEmpty()) {
                String x = todo.removeLast();
                if (!x.equals(c) && above.add(x)) {
                    todo.addAll(direct.getOrDefault(x, Set.of()));
                }
            }
            for (String a : above) {
                closure.add(Triple.create(NodeFactory.createURI(c), RDFS.subClassOf.asNode(), NodeFactory.createURI(a)));
            }
        }
        return new OntologyModel(ontologyIri, versionIri, Collections.unmodifiableMap(classes), Collections.unmodifiableMap(slots),
                Collections.unmodifiableSet(propIris), List.copyOf(closure), Shapes.parse(s));
    }

    private static Slot slot(String p, Graph o, Graph s, Set<String> enums, Set<String> classIris) {
        Node pn = NodeFactory.createURI(p);
        String range = o.find(pn, RDFS.range.asNode(), Node.ANY).toList().stream().map(Triple::getObject).filter(Node::isURI).map(Node::getURI)
                .sorted().findFirst().orElse(null);
        // sh:in on any property shape of this path: the members the shapes accept
        Map<String, Term> members = new LinkedHashMap<>();
        String shDatatype = null;
        for (Triple t : s.find(Node.ANY, NodeFactory.createURI(SH + "path"), pn).toList()) {
            Node shape = t.getSubject();
            for (Triple in : s.find(shape, NodeFactory.createURI(SH + "in"), Node.ANY).toList()) {
                for (Node m : GraphList.members(new org.apache.jena.sparql.util.graph.GNode(s, in.getObject()))) {
                    if (m.isLiteral()) {
                        members.putIfAbsent(m.getLiteralLexicalForm(), term(m));
                    } else if (m.isURI()) {
                        String local = localName(m.getURI());
                        members.putIfAbsent(local, term(m));
                        int dot = local.lastIndexOf('.');
                        if (dot >= 0) {                                             // suci:Sector.BANK is written BANK
                            members.putIfAbsent(local.substring(dot + 1), term(m));
                        }
                    }
                }
            }
            for (Triple dt : s.find(shape, NodeFactory.createURI(SH + "datatype"), Node.ANY).toList()) {
                if (dt.getObject().isURI() && shDatatype == null) {
                    shDatatype = dt.getObject().getURI();
                }
            }
        }
        if (members.isEmpty() && range != null && enums.contains(range)) {
            for (Triple t : o.find(NodeFactory.createURI(range), NodeFactory.createURI(LINKML + "permissible_values"), Node.ANY).toList()) {
                if (t.getObject().isURI()) {
                    String local = localName(t.getObject().getURI());
                    members.putIfAbsent(local.substring(local.lastIndexOf('.') + 1), term(t.getObject()));
                }
            }
        }
        if (!members.isEmpty()) {
            return new Slot(p, Kind.ENUM, null, range, Collections.unmodifiableMap(members));
        }
        if (range != null && range.startsWith(XSD.getURI())) {
            return new Slot(p, Kind.LITERAL, range, null, Map.of());
        }
        if (range != null && range.startsWith(LINKML)) {
            return new Slot(p, Kind.LITERAL, linkmlType(range.substring(LINKML.length()), shDatatype), null, Map.of());
        }
        if (range != null && classIris.contains(range)) {
            return new Slot(p, Kind.OBJECT, null, range, Map.of());
        }
        return new Slot(p, Kind.LITERAL, shDatatype != null ? shDatatype : XSD.xstring.getURI(), null, Map.of());
    }

    /** LinkML's built-in types, as the XSD datatypes its generators give them. */
    private static String linkmlType(String name, String fallback) {
        String x = switch (name) {
            case "String", "Ncname", "Objectidentifier", "Nodeidentifier", "Curie" -> "string";
            case "Integer" -> "integer";
            case "Decimal" -> "decimal";
            case "Float" -> "float";
            case "Double" -> "double";
            case "Boolean" -> "boolean";
            case "Date", "XSDDate" -> "date";
            case "Datetime" -> "dateTime";
            case "Time" -> "time";
            case "Uri", "Uriorcurie" -> "anyURI";
            default -> null;
        };
        return x != null ? XSD.getURI() + x : fallback != null ? fallback : XSD.xstring.getURI();
    }

    static Term term(Node n) {
        if (n.isURI()) {
            return new Term.Iri(n.getURI());
        }
        if (n.isLiteral()) {
            String lang = n.getLiteralLanguage();
            return lang == null || lang.isEmpty() ? new Term.Literal(n.getLiteralLexicalForm(), new Term.Iri(n.getLiteralDatatypeURI()), null)
                    : new Term.Literal(n.getLiteralLexicalForm(), Term.Literal.LANG_STRING, lang);
        }
        throw new IllegalArgumentException("not an IRI or a literal: " + n);
    }

    /** The part of an IRI after its last {@code #} or {@code /} (a URN: after its last {@code :}). */
    public static String localName(String iri) {
        int i = Math.max(iri.lastIndexOf('#'), iri.lastIndexOf('/'));
        return iri.substring((i >= 0 ? i : iri.lastIndexOf(':')) + 1);
    }

    private static Graph parse(String turtle, String base) {
        Graph g = GraphFactory.createDefaultGraph();
        RDFParser.create().fromString(turtle).lang(Lang.TURTLE).base(base).parse(g);
        return g;
    }

    public String ontologyIri() {
        return ontologyIri;
    }

    public String versionIri() {
        return versionIri;
    }

    /** The class with this local name, if this ontology declares one. */
    public Optional<String> classNamed(String localName) {
        return Optional.ofNullable(classes.get(localName));
    }

    /** The property with this local name, if this ontology declares one. */
    public Optional<Slot> slot(String localName) {
        return Optional.ofNullable(slots.get(localName));
    }

    /** Whether this ontology declares the property (its triples are in this ontology's slice of the data). */
    public boolean declares(String propertyIri) {
        return properties.contains(propertyIri);
    }

    /** {@code C rdfs:subClassOf D} for every named class and every named class above it. */
    public List<Triple> subClassClosure() {
        return subClassClosure;
    }

    public Shapes shapes() {
        return shapes;
    }
}
