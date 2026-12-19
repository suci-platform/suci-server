// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.ontology.OntologyModel;
import com.ash.suci.ontology.ShaclGate;
import java.io.InputStream;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.jena.atlas.json.JSON;
import org.apache.jena.atlas.json.JsonObject;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.sparql.graph.GraphFactory;
import org.junit.jupiter.api.Test;

/**
 * The gate on the test ontology (suci-testdata/ontology/suci-test.yaml, compiled): front matter that conforms passes; a missing required
 * slot, a key a closed shape does not allow, an enumeration value outside sh:in and a class no ontology declares are each caught; the
 * same Edition always gives the same graph and the same report.
 */
class ShaclGateTest {

    static final String T = "https://ns.suci.example/test#";
    static final String EDITION = "urn:dn:cn=Credit%20Policy,ou=Credit,ou=Risk,o=Bank@3";

    static Map<String, String> bundle;

    static Map<String, String> bundle() throws Exception {
        if (bundle == null) {
            try (InputStream in = ShaclGateTest.class.getResourceAsStream("/ontology/suci-test-bundle.json")) {
                JsonObject b = JSON.parse(in);
                bundle = Map.of("ontologyIri", b.get("ontologyIri").getAsString().value(), "versionIri", b.get("versionIri").getAsString().value(),
                        "owl", b.get("owl").getAsString().value(), "shacl", b.get("shacl").getAsString().value());
            }
        }
        return bundle;
    }

    /** The bundled Edition, and a stricter one (0.2.0) where a Policy must name its owner. */
    static ShaclGate gate() throws Exception {
        Map<String, String> b = bundle();
        String strictShacl = b.get("shacl").replace("_:c14n62 sh:class suci:Role ;", "_:c14n62 sh:class suci:Role ;\n\tsh:minCount 1 ;");
        if (strictShacl.equals(b.get("shacl"))) {
            throw new IllegalStateException("the test bundle changed: the Policy's owner shape was not found");
        }
        return new ShaclGate(v -> switch (v) {
            case "https://ns.suci.example/test/0.1.0" -> new ShaclGate.Source(b.get("ontologyIri"), b.get("owl"), b.get("shacl"));
            case "https://ns.suci.example/test/0.2.0" -> new ShaclGate.Source(b.get("ontologyIri"), b.get("owl"), strictShacl);
            default -> null;
        }, 8);
    }

    static Map<String, Object> fm(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    record Run(EditionGraphBuilder.Built built, ShaclGate.Result result) {
    }

    static Run run(ShaclGate g, String version, Map<String, Object> frontMatter) {
        List<OntologyModel> bound = version == null ? List.of() : List.of(g.model("https://ns.suci.example/test/" + version));
        EditionGraphBuilder.Built built = EditionGraphBuilder.build(EDITION, frontMatter, bound);
        return new Run(built, g.validate(built.quads(), bound));
    }

    static final Map<String, Object> POLICY = fm("type", "Policy", "title", "Counterparty Credit Policy", "owner", "Chief Risk Officer",
            "effective_from", "2026-01-31T00:00:00Z", "classification", "INTERNAL");

    @Test
    void aConformingPolicyPasses() throws Exception {
        Run r = run(gate(), "0.1.0", POLICY);
        assertEquals(EditionGraphBuilder.Typed.CLASS, r.built().typed());
        assertEquals(T + "Policy", r.built().classIri());
        assertTrue(r.result().conforms(), r.result().reportTtl());
        assertEquals(0, r.result().violations());
        String nq = String.join("\n", r.built().quads().stream().map(NQuads::line).toList());
        assertTrue(nq.contains("<" + T + "effective_from> \"2026-01-31\"^^<http://www.w3.org/2001/XMLSchema#date>"), "a YAML date is an xsd:date: " + nq);
        assertTrue(nq.contains("<" + EDITION + "#owner=Chief%20Risk%20Officer> <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> <" + T + "Role>"), nq);
        assertTrue(r.built().quads().stream().noneMatch(q -> q.subject() instanceof Term.BlankNode || q.object() instanceof Term.BlankNode), "no blank nodes");
        assertTrue(r.built().quads().stream().allMatch(q -> q.graph().value().equals(EDITION)));
    }

    @Test
    void aPolicyMissingARequiredOwnerFails() throws Exception {
        Map<String, Object> noOwner = new LinkedHashMap<>(POLICY);
        noOwner.remove("owner");
        assertTrue(run(gate(), "0.1.0", noOwner).result().conforms(), "0.1.0 does not require an owner");
        Run r = run(gate(), "0.2.0", noOwner);
        assertFalse(r.result().conforms());
        assertEquals(1, r.result().violations());
        assertTrue(r.result().reportTtl().contains("sh:MinCountConstraintComponent") || r.result().reportTtl().contains("MinCountConstraintComponent"),
                r.result().reportTtl());
        assertTrue(r.result().reportTtl().contains("<" + T + "owner>"), r.result().reportTtl());
        assertTrue(r.result().reportTtl().contains("<https://ns.suci.example/test/0.2.0>"), "the report names what it checked against");
        assertReportIsTurtle(r.result().reportTtl(), false);
    }

    @Test
    void anUnknownKeyIsRefusedByTheClosedShape() throws Exception {
        Map<String, Object> extra = new LinkedHashMap<>(POLICY);
        extra.put("colour", "blue");
        Run r = run(gate(), "0.1.0", extra);
        assertFalse(r.result().conforms());
        assertTrue(r.result().reportTtl().contains("ClosedConstraintComponent"), r.result().reportTtl());
        assertTrue(r.result().reportTtl().contains("<urn:suci:fm:colour>"), r.result().reportTtl());
    }

    @Test
    void anEnumerationValueOutsideShInFails() throws Exception {
        Map<String, Object> cp = fm("type", "Counterparty", "legal_name", "Acme Bank AG", "sector", "BANK", "lei", "5493001KJTIIGC8Y1R12", "country", "DE");
        assertTrue(run(gate(), "0.1.0", cp).result().conforms(), run(gate(), "0.1.0", cp).result().reportTtl());
        cp.put("sector", "PIRATE");
        Run r = run(gate(), "0.1.0", cp);
        assertFalse(r.result().conforms());
        assertTrue(r.result().reportTtl().contains("InConstraintComponent") && r.result().reportTtl().contains("\"PIRATE\""), r.result().reportTtl());
        // and the subclass closure reaches the superclass's shape: a Counterparty is a LegalEntity, which needs a legal name
        cp.put("sector", "BANK");
        cp.remove("legal_name");
        assertFalse(run(gate(), "0.1.0", cp).result().conforms());
    }

    @Test
    void aClassNoBoundOntologyDeclaresIsUnknown() throws Exception {
        Run r = run(gate(), "0.1.0", fm("type", "Spaceship", "title", "x"));
        assertEquals(EditionGraphBuilder.Typed.UNKNOWN_CLASS, r.built().typed());
        ShaclGate.Result u = ShaclGate.unknownClass(EDITION, "Spaceship", List.of("https://ns.suci.example/test/0.1.0"));
        assertFalse(u.conforms());
        assertTrue(u.reportTtl().contains("UnknownClassConstraintComponent") && u.reportTtl().contains("'Spaceship'"), u.reportTtl());
        assertReportIsTurtle(u.reportTtl(), false);
        assertReportIsTurtle(ShaclGate.unparseable(EDITION, "the front matter is not valid YAML: x", List.of()).reportTtl(), false);
        // no type at all: nothing is an instance of anything, so no shape applies
        Run untyped = run(gate(), "0.1.0", fm("title", "a note"));
        assertEquals(EditionGraphBuilder.Typed.UNTYPED, untyped.built().typed());
        assertTrue(untyped.result().conforms());
    }

    @Test
    void noBindingsPasses() throws Exception {
        Run r = run(gate(), null, POLICY);
        assertTrue(r.result().conforms());
        assertTrue(r.result().versionIris().isEmpty());
        assertEquals(EditionGraphBuilder.Typed.UNKNOWN_CLASS, r.built().typed(), "nothing declares Policy; the gate passes it all the same");
        assertReportIsTurtle(r.result().reportTtl(), true);
    }

    @Test
    void twoRunsGiveTheSameGraphAndTheSameReport() throws Exception {
        Map<String, Object> bad = new LinkedHashMap<>(POLICY);
        bad.remove("owner");
        bad.put("zeta", List.of("b", "a"));
        bad.put("classification", "SECRET");
        Run a = run(gate(), "0.2.0", bad), b = run(gate(), "0.2.0", bad);          // separate gates: the shapes are parsed afresh
        Map<String, Object> reordered = new LinkedHashMap<>();
        List<String> keys = new java.util.ArrayList<>(bad.keySet());
        java.util.Collections.reverse(keys);
        keys.forEach(k -> reordered.put(k, bad.get(k)));
        Run c = run(gate(), "0.2.0", reordered);
        assertTrue(a.result().violations() >= 3, a.result().reportTtl());          // the owner, the classification, the unknown key
        for (Run x : List.of(b, c)) {
            assertEquals(a.built().graphSha256(), x.built().graphSha256());
            assertEquals(a.built().quads(), x.built().quads());
            assertEquals(a.result().reportSha256(), x.result().reportSha256());
            assertEquals(a.result().reportTtl(), x.result().reportTtl());
        }
        assertNotEquals(a.built().graphSha256(), run(gate(), "0.2.0", POLICY).built().graphSha256());
    }

    @Test
    void provenanceStatesTheEditionWithoutTheClock() throws Exception {
        UUID card = UUID.fromString("00000000-0000-0000-0000-000000000003");
        Instant at = Instant.parse("2026-12-19T10:15:30.123456Z");
        var facts = new EditionProvenance.Facts(card, EDITION, EDITION.replace("@3", "@2"), at, "wes", "c".repeat(64),
                List.of("https://ns.suci.example/test/0.1.0"));
        List<Quad> one = EditionProvenance.build(facts);
        Thread.sleep(5);
        assertEquals(one, EditionProvenance.build(facts));
        String nq = String.join("\n", one.stream().map(NQuads::line).toList());
        for (String s : List.of("<http://www.w3.org/ns/prov#generatedAtTime> \"2026-12-19T10:15:30.123456Z\"^^<http://www.w3.org/2001/XMLSchema#dateTime>",
                "<http://www.w3.org/ns/prov#wasRevisionOf> <" + EDITION.replace("@3", "@2") + ">", "<http://www.w3.org/ns/prov#wasAttributedTo> <urn:suci:principal:wes>",
                "<http://purl.org/dc/terms/conformsTo> <https://ns.suci.example/test/0.1.0>", "<urn:suci:vocab:sha256> \"" + "c".repeat(64) + "\"",
                "<http://www.w3.org/ns/prov#used> <urn:suci:content:sha256:" + "c".repeat(64) + ">",
                "<http://www.w3.org/ns/prov#wasAssociatedWith> <urn:suci:software:tier1/1>", "<urn:suci:vocab:Edition>")) {
            assertTrue(nq.contains(s), s + " in\n" + nq);
        }
    }

    static void assertReportIsTurtle(String ttl, boolean conforms) {
        Graph g = GraphFactory.createDefaultGraph();
        RDFParser.create().fromString(ttl).lang(Lang.TURTLE).parse(g);
        Node c = NodeFactory.createURI("http://www.w3.org/ns/shacl#conforms");
        assertTrue(g.contains(Node.ANY, c, NodeFactory.createLiteralDT(String.valueOf(conforms), org.apache.jena.datatypes.xsd.XSDDatatype.XSDboolean)), ttl);
    }
}
