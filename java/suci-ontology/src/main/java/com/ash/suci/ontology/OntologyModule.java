// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ontology;

/** The module's identity, read by the server's wiring check. */
public final class OntologyModule {
    /** The Maven artifact of this module. */
    public static final String ARTIFACT = "suci-ontology";

    /** What the module is responsible for. */
    public static final String RESPONSIBILITY = "Ontology inheritance, the SHACL gate, ontology Editions.";

    private OntologyModule() {
    }
}
