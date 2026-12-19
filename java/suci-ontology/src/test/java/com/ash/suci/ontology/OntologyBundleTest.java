// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ontology;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** What the server accepts as an ontology Edition, from a small bundle written here. */
class OntologyBundleTest {

    static final String IRI = "https://ns.test.example/risk";
    static final String VERSION_IRI = IRI + "/1.0.0";
    static final String OWL = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix risk: <https://ns.test.example/risk#> .
            <https://ns.test.example/risk> a owl:Ontology ; owl:versionIRI <https://ns.test.example/risk/1.0.0> .
            risk:Counterparty a owl:Class ; rdfs:label "Counterparty" .
            """;
    static final String SHACL = """
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix risk: <https://ns.test.example/risk#> .
            risk:CounterpartyShape a sh:NodeShape ; sh:targetClass risk:Counterparty ; sh:closed true .
            """;
    static final String LINKML = "id: https://ns.test.example/risk\nname: risk\nclasses:\n  Counterparty: {}\n";

    static Map<String, String> sha(String linkml, String owl, String shacl) {
        Map<String, String> m = new HashMap<>();
        m.put("linkml", OntologyBundle.sha256(linkml));
        m.put("owl", OntologyBundle.sha256(owl));
        m.put("shacl", OntologyBundle.sha256(shacl));
        return m;
    }

    static OntologyBundle check(String format, String iri, String versionIri, String owl, String shacl, Map<String, String> sha) {
        return OntologyBundle.check(format, iri, versionIri, "1.0.0", "Risk", LINKML, owl, shacl, sha);
    }

    @Test
    void aGoodBundleIsAccepted() {
        OntologyBundle b = check(OntologyBundle.FORMAT, IRI, VERSION_IRI, OWL, SHACL, sha(LINKML, OWL, SHACL));
        assertEquals(VERSION_IRI, b.versionIri());
        assertEquals(OntologyBundle.sha256(OWL), b.owlSha256());
    }

    @Test
    void everyCheckRefusesWithOneSentence() {
        Map<String, String> good = sha(LINKML, OWL, SHACL);
        assertThrows(OntologyBundle.Refused.class, () -> check("suci-ontology-bundle/2", IRI, VERSION_IRI, OWL, SHACL, good));
        Map<String, String> tampered = new HashMap<>(good);
        tampered.put("owl", "0".repeat(64));
        var e = assertThrows(OntologyBundle.Refused.class, () -> check(OntologyBundle.FORMAT, IRI, VERSION_IRI, OWL, SHACL, tampered));
        assertTrue(e.getMessage().contains("SHA-256 of the owl"), e.getMessage());
        String broken = OWL + "risk:Oops a \n";
        e = assertThrows(OntologyBundle.Refused.class, () -> check(OntologyBundle.FORMAT, IRI, VERSION_IRI, broken, SHACL, sha(LINKML, broken, SHACL)));
        assertTrue(e.getMessage().startsWith("the OWL is not valid Turtle"), e.getMessage());
        String badShacl = "sh:Shape a sh:NodeShape .";                              // an undeclared prefix
        e = assertThrows(OntologyBundle.Refused.class, () -> check(OntologyBundle.FORMAT, IRI, VERSION_IRI, OWL, badShacl, sha(LINKML, OWL, badShacl)));
        assertTrue(e.getMessage().startsWith("the SHACL is not valid Turtle"), e.getMessage());
        e = assertThrows(OntologyBundle.Refused.class, () -> check(OntologyBundle.FORMAT, IRI, IRI + "/2.0.0", OWL, SHACL, good));
        assertTrue(e.getMessage().contains("owl:versionIRI"), e.getMessage());
        e = assertThrows(OntologyBundle.Refused.class, () -> check(OntologyBundle.FORMAT, "https://ns.test.example/other", VERSION_IRI, OWL, SHACL, good));
        assertTrue(e.getMessage().contains("a owl:Ontology"), e.getMessage());
        assertThrows(OntologyBundle.Refused.class, () -> check(OntologyBundle.FORMAT, "not an iri", VERSION_IRI, OWL, SHACL, good));
        assertThrows(OntologyBundle.Refused.class, () -> check(OntologyBundle.FORMAT, IRI, VERSION_IRI, OWL, SHACL, null));
    }

    @Test
    void deeplyNestedTurtleIsRefusedNotAServerError() {
        int depth = 500_000;                                                  // about 2 MB: well under the 8 MiB a bundle may be
        String nested = OWL + "risk:Deep risk:list " + "(".repeat(depth) + ")".repeat(depth) + " .\n";
        var e = assertThrows(OntologyBundle.Refused.class, () -> check(OntologyBundle.FORMAT, IRI, VERSION_IRI, nested, SHACL, sha(LINKML, nested, SHACL)));
        assertTrue(e.getMessage().startsWith("the OWL is"), e.getMessage());
        String nestedBlank = OWL + "risk:Deep risk:p " + "[ risk:p ".repeat(depth) + "]".repeat(depth) + " .\n";
        e = assertThrows(OntologyBundle.Refused.class,
                () -> check(OntologyBundle.FORMAT, IRI, VERSION_IRI, nestedBlank, SHACL, sha(LINKML, nestedBlank, SHACL)));
        assertTrue(e.getMessage().startsWith("the OWL is"), e.getMessage());
    }

    @Test
    void aBadIriInTheTurtleIsRefusedNotAServerError() {
        String badIri = OWL + "<http://exa mple/x> a risk:Counterparty .\n";
        var e = assertThrows(OntologyBundle.Refused.class, () -> check(OntologyBundle.FORMAT, IRI, VERSION_IRI, badIri, SHACL, sha(LINKML, badIri, SHACL)));
        assertTrue(e.getMessage().startsWith("the OWL is not valid Turtle"), e.getMessage());
    }

    @Test
    void noTextMayHoldANul() {
        String nul = OWL + "# \u0000\n";
        var e = assertThrows(OntologyBundle.Refused.class, () -> check(OntologyBundle.FORMAT, IRI, VERSION_IRI, nul, SHACL, sha(LINKML, nul, SHACL)));
        assertTrue(e.getMessage().contains("NUL"), e.getMessage());
        e = assertThrows(OntologyBundle.Refused.class, () -> OntologyBundle.check(OntologyBundle.FORMAT, IRI, VERSION_IRI, "1.0.0", "Ri\u0000sk", LINKML, OWL,
                SHACL, sha(LINKML, OWL, SHACL)));
        assertTrue(e.getMessage().contains("title"), e.getMessage());
    }
}
