// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ontology;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.model.Term;
import java.io.InputStream;
import org.apache.jena.atlas.json.JSON;
import org.apache.jena.atlas.json.JsonObject;
import org.junit.jupiter.api.Test;

/** The compiled view of the test ontology (suci-testdata/ontology/suci-test.yaml, as the compiler bundled it), and SHACL Core only. */
class OntologyModelTest {

    static final String T = "https://ns.suci.example/test#";
    static final String XSD = "http://www.w3.org/2001/XMLSchema#";

    static JsonObject bundle() throws Exception {
        try (InputStream in = OntologyModelTest.class.getResourceAsStream("/ontology/suci-test-bundle.json")) {
            return JSON.parse(in);
        }
    }

    static OntologyModel model() throws Exception {
        JsonObject b = bundle();
        return OntologyModel.compile(b.get("ontologyIri").getAsString().value(), b.get("versionIri").getAsString().value(),
                b.get("owl").getAsString().value(), b.get("shacl").getAsString().value());
    }

    @Test
    void classesPropertiesAndEnumerationsByTheirLocalNames() throws Exception {
        OntologyModel m = model();
        assertEquals(T + "Policy", m.classNamed("Policy").orElseThrow());
        assertEquals(T + "Document", m.classNamed("Document").orElseThrow(), "abstract classes are classes too");
        assertTrue(m.classNamed("Sector").isEmpty() && m.classNamed("Sector.BANK").isEmpty(), "an enumeration and its values are not classes");

        OntologyModel.Slot owner = m.slot("owner").orElseThrow();
        assertEquals(OntologyModel.Kind.OBJECT, owner.kind());
        assertEquals(T + "Role", owner.rangeClass());
        assertEquals(XSD + "date", m.slot("effective_from").orElseThrow().datatype(), "linkml:Date is xsd:date");
        assertEquals(XSD + "decimal", m.slot("amount").orElseThrow().datatype());
        assertEquals(XSD + "string", m.slot("title").orElseThrow().datatype(), "no range: a string");
        OntologyModel.Slot sector = m.slot("sector").orElseThrow();
        assertEquals(OntologyModel.Kind.ENUM, sector.kind());
        assertEquals(Term.Literal.of("BANK"), sector.members().get("BANK"), "the member sh:in lists, as written there");
        assertFalse(sector.members().containsKey("PIRATE"));
        assertTrue(m.declares(T + "legal_name") && !m.declares(T + "nothing"));
        assertTrue(m.subClassClosure().stream().anyMatch(t -> t.getSubject().getURI().equals(T + "Counterparty")
                && t.getObject().getURI().equals(T + "LegalEntity")));
        assertTrue(m.subClassClosure().stream().anyMatch(t -> t.getSubject().getURI().equals(T + "Policy") && t.getObject().getURI().equals(T + "Document")));
    }

    @Test
    void shapesBeyondShaclCoreAreRefused() throws Exception {
        String owl = """
                <https://ns.test.example/x> a <http://www.w3.org/2002/07/owl#Ontology> ;
                    <http://www.w3.org/2002/07/owl#versionIRI> <https://ns.test.example/x/1> .
                """;
        String sparql = """
                @prefix sh: <http://www.w3.org/ns/shacl#> .
                <urn:x:s> a sh:NodeShape ; sh:targetClass <urn:x:C> ; sh:sparql [ sh:select "SELECT $this WHERE { }" ] .
                """;
        String js = """
                @prefix sh: <http://www.w3.org/ns/shacl#> .
                <urn:x:s> a sh:NodeShape ; sh:js [ a sh:JSConstraint ; sh:jsFunctionName "f" ] .
                """;
        for (String shacl : new String[] {sparql, js}) {
            var sha = new java.util.HashMap<String, String>();
            sha.put("linkml", OntologyBundle.sha256("id: x"));
            sha.put("owl", OntologyBundle.sha256(owl));
            sha.put("shacl", OntologyBundle.sha256(shacl));
            var e = assertThrows(OntologyBundle.Refused.class, () -> OntologyBundle.check(OntologyBundle.FORMAT, "https://ns.test.example/x",
                    "https://ns.test.example/x/1", "1", "X", "id: x", owl, shacl, sha));
            assertEquals("the SHACL uses sh:sparql or sh:js, and only SHACL Core is accepted.", e.getMessage());
            assertThrows(OntologyBundle.Refused.class, () -> OntologyModel.compile("https://ns.test.example/x", "https://ns.test.example/x/1", owl, shacl),
                    "nor compiled for the gate, if one was published before the rule");
        }
    }
}
