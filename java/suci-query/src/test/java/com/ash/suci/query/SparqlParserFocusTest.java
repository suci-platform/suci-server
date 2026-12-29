// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ash.suci.graph.spi.GraphException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A dataset clause may name one Shelf, {@code urn:focus:<shelfId>} (S13 §4), and nothing else: the scope decides the graphs. */
class SparqlParserFocusTest {

    static final String ID = "5e1f0000-0000-4000-8000-0000000000cc";

    @Test
    void aQueryWithoutADatasetNamesNoShelf() {
        assertNull(SparqlParser.parse("SELECT ?s WHERE { ?s ?p ?o }").focus());
    }

    @Test
    void fromAndFromNamedMayNameOneShelf() {
        assertEquals("urn:focus:" + ID, SparqlParser.parse("SELECT ?s FROM <urn:focus:" + ID + "> WHERE { ?s ?p ?o }").focus());
        assertEquals("urn:focus:" + ID, SparqlParser.parse("SELECT ?g FROM NAMED <urn:focus:" + ID + "> WHERE { GRAPH ?g { ?s ?p ?o } }").focus());
        assertEquals("urn:focus:" + ID, SparqlParser.parse("ASK FROM <urn:focus:" + ID.toUpperCase() + "> FROM NAMED <urn:focus:" + ID
                + "> WHERE { ?s ?p ?o }").focus().toLowerCase());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT ?s FROM <urn:kg:x> WHERE { ?s ?p ?o }",
        "SELECT ?s FROM <urn:focus:" + ID + "> FROM <urn:kg:x> WHERE { ?s ?p ?o }",
        "SELECT ?s FROM <urn:focus:" + ID + "> FROM NAMED <urn:focus:5e1f0000-0000-4000-8000-0000000000dd> WHERE { ?s ?p ?o }",
        "SELECT ?s FROM <urn:focus:" + ID + "/5e1f0000-0000-4000-8000-0000000000dd> WHERE { ?s ?p ?o }",
        "SELECT ?s FROM <urn:focus:not-a-shelf> WHERE { ?s ?p ?o }",
    })
    void anyOtherDatasetIsRefused(String q) {
        GraphException e = assertThrows(GraphException.class, () -> SparqlParser.parse(q));
        assertEquals(GraphException.Kind.UNSUPPORTED, e.kind());
        assertEquals("FROM and FROM NAMED may name one shelf only, as urn:focus:<shelfId>: the scope decides the graphs.", e.getMessage());
    }
}
