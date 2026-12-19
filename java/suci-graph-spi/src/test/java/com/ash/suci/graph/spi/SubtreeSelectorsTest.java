// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Term;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The tier and Domain KG selectors of a subtree scope (Sprint 9): defaults, refusals, and narrowing that never widens. */
class SubtreeSelectorsTest {

    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final List<CallNumber> RISK = List.of(CallNumber.parse("ou=risk,o=bank"));
    private static final Term.Iri FIBO = new Term.Iri("urn:kg:fibo"), LEI = new Term.Iri("urn:kg:lei");

    @Test
    void theOldFormAdmitsEditionsAndDomainSlicesOfEveryKg() {
        GraphScope.Rule.Subtrees s = new GraphScope.Rule.Subtrees(RISK, List.of(), NOW, NOW);
        assertEquals(Set.of(GraphTier.EDITION, GraphTier.DOMAIN), s.tiers());
        assertNull(s.kgs());
    }

    @Test
    void emptySelectorsAreUnscopedAndKgsAreKgs() {
        assertEquals(GraphException.Kind.UNSCOPED,
                assertThrows(GraphException.class, () -> new GraphScope.Rule.Subtrees(RISK, List.of(), NOW, NOW, Set.of(), null)).kind());
        assertEquals(GraphException.Kind.UNSCOPED,
                assertThrows(GraphException.class, () -> new GraphScope.Rule.Subtrees(RISK, List.of(), NOW, NOW, null, Set.of())).kind());
        assertThrows(IllegalArgumentException.class, () -> new GraphScope.Rule.Subtrees(RISK, List.of(), NOW, NOW, null, Set.of(new Term.Iri("urn:dn:x"))));
    }

    @Test
    void narrowingOnlyNarrows() {
        GraphScope.Rule.Subtrees s = new GraphScope.Rule.Subtrees(RISK, List.of(), NOW, NOW, Set.of(GraphTier.DOMAIN), Set.of(FIBO));
        assertEquals(Set.of(GraphTier.DOMAIN), s.narrowTiers(Set.of(GraphTier.DOMAIN, GraphTier.EDITION, GraphTier.SHELF)).tiers());
        assertEquals(Set.of(FIBO), s.narrowKgs(Set.of(FIBO, LEI)).kgs());
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class, () -> s.narrowKgs(Set.of(LEI))).kind());
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class, () -> s.narrowTiers(Set.of(GraphTier.SHELF))).kind());
        GraphScope.Rule.Subtrees any = new GraphScope.Rule.Subtrees(RISK, List.of(), NOW, NOW);
        assertEquals(Set.of(LEI), any.narrowKgs(Set.of(LEI)).kgs());
        assertEquals(RISK, any.narrowKgs(Set.of(LEI)).allowed());
    }
}
