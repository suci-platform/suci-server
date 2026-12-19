// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.Term;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** A scope always restricts: null or empty is refused as UNSCOPED; a subtree scope cannot be read as a set of graphs. */
class GraphScopeTest {

    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");

    @Test
    void nullOrEmptyScopesAreUnscoped() {
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class, () -> GraphScope.require(null)).kind());
        assertEquals(GraphException.Kind.UNSCOPED,
                assertThrows(GraphException.class, () -> new GraphScope((GraphScope.Rule) null, NOW, "u", null)).kind());
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class, () -> new GraphScope(Set.of(), NOW, "u", null)).kind());
        assertEquals(GraphException.Kind.UNSCOPED,
                assertThrows(GraphException.class, () -> new GraphScope.Rule.Subtrees(List.of(), List.of(), NOW, NOW)).kind());
    }

    @Test
    void graphsAndSubtrees() {
        Term.Iri g = new Term.Iri("urn:dn:x");
        GraphScope byGraphs = GraphScope.require(new GraphScope(Set.of(g), NOW, "u", "t"));
        assertEquals(Set.of(g), byGraphs.graphs());
        GraphScope bySubtree = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("ou=risk,o=bank")), null, NOW, NOW), NOW, "u", null);
        assertEquals(List.of(), ((GraphScope.Rule.Subtrees) bySubtree.rule()).denied());
        assertEquals(GraphException.Kind.UNSUPPORTED, assertThrows(GraphException.class, bySubtree::graphs).kind());
    }
}
