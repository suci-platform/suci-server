// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.app.security.SubtreeScope;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ash.suci.core.CallNumber;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The intersection behind an agent's scope and {@code under}: it meets at the deeper node, and every denial holds. */
class GraphScopesTest {

    static CallNumber cn(String s) {
        return CallNumber.parse(s);
    }

    static SubtreeScope scope(List<String> allowed, List<String> denied) {
        return new SubtreeScope(allowed.stream().map(GraphScopesTest::cn).toList(), denied.stream().map(GraphScopesTest::cn).toList());
    }

    @Test
    void meetsAtTheDeeperNode() {
        var s = SubtreeScope.intersect(scope(List.of("o=Bank"), List.of()), scope(List.of("ou=Risk,o=Bank", "o=Vault"), List.of()));
        assertEquals(List.of(cn("ou=Risk,o=Bank")), s.allowed());
        assertEquals(List.of(), s.denied());
    }

    @Test
    void disjointScopesMeetNowhere() {
        var s = SubtreeScope.intersect(scope(List.of("ou=Risk,o=Bank"), List.of()), scope(List.of("ou=Treasury,o=Bank"), List.of()));
        assertEquals(List.of(), s.allowed());
    }

    @Test
    void aDenialOfEitherHolds() {
        var s = SubtreeScope.intersect(scope(List.of("o=Bank"), List.of("ou=Treasury,o=Bank")), scope(List.of("o=Bank"), List.of("ou=Desk,ou=Risk,o=Bank")));
        assertEquals(List.of(cn("o=Bank")), s.allowed());
        assertEquals(List.of(cn("ou=Desk,ou=Risk,o=Bank"), cn("ou=Treasury,o=Bank")).stream().sorted((a, b) -> a.ltree().compareTo(b.ltree())).toList(),
                s.denied());
        var under = s.under(cn("ou=Treasury,o=Bank"));
        assertEquals(List.of(), under.allowed(), "under a denied subtree nothing is left");
        var risk = s.under(cn("ou=Risk,o=Bank"));
        assertEquals(List.of(cn("ou=Risk,o=Bank")), risk.allowed());
        assertEquals(List.of(cn("ou=Desk,ou=Risk,o=Bank")), risk.denied(), "only the denials that cut into what is left");
    }
}
