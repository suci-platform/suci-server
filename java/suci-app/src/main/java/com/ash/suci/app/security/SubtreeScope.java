// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.security;

import com.ash.suci.core.CallNumber;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Allowed and denied subtrees of the Library: a Library Card's reach, and what two cards both reach. */
public record SubtreeScope(List<CallNumber> allowed, List<CallNumber> denied) {

    public SubtreeScope {
        allowed = List.copyOf(allowed);
        denied = List.copyOf(denied);
    }

    /**
     * What both scopes admit: each pair of allowed subtrees meets at the deeper one (or not at all), and a denial of either holds. A subtree
     * left wholly inside a denial is dropped; the denials kept are those that cut into what is left.
     */
    public static SubtreeScope intersect(SubtreeScope a, SubtreeScope b) {
        Set<CallNumber> allowed = new LinkedHashSet<>();
        for (CallNumber x : a.allowed()) {
            for (CallNumber y : b.allowed()) {
                if (x.contains(y)) {
                    allowed.add(y);
                } else if (y.contains(x)) {
                    allowed.add(x);
                }
            }
        }
        Set<CallNumber> deny = new LinkedHashSet<>(a.denied());
        deny.addAll(b.denied());
        List<CallNumber> keptAllowed = outermost(allowed).stream().filter(x -> deny.stream().noneMatch(d -> d.contains(x))).toList();
        List<CallNumber> keptDenied = outermost(deny).stream().filter(d -> keptAllowed.stream().anyMatch(x -> x.contains(d))).toList();
        return new SubtreeScope(keptAllowed, keptAllowed.isEmpty() ? List.of() : keptDenied);
    }

    /** The narrowest of a scope and one subtree ({@code under}): what is allowed beneath or above it, met at the deeper node. */
    public SubtreeScope under(CallNumber under) {
        return intersect(this, new SubtreeScope(List.of(under), List.of()));
    }

    public boolean covers(CallNumber node) {
        return allowed.stream().anyMatch(a -> a.contains(node)) && denied.stream().noneMatch(d -> d.contains(node));
    }

    private static List<CallNumber> outermost(Set<CallNumber> set) {
        List<CallNumber> out = new ArrayList<>();
        for (CallNumber x : set) {
            if (set.stream().noneMatch(y -> !y.equals(x) && y.contains(x))) {
                out.add(x);
            }
        }
        out.sort((p, q) -> p.ltree().compareTo(q.ltree()));
        return out;
    }
}
