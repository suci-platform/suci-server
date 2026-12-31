// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.access;

import com.ash.suci.core.CallNumber;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * What one principal may reach with one permission, as of one bitemporal point: the subtrees allowed (directly, through a group, or
 * through a role) minus the subtrees denied. Every query, search and graph hop is restricted to it. {@code identities} are the
 * principal and every group it was in at that point.
 */
public record CardScope(String principalId, Permission permission, AsOf asOf, Set<String> identities, List<CallNumber> allowed, List<CallNumber> denied) {

    public CardScope {
        identities = Set.copyOf(identities);
        allowed = List.copyOf(allowed);
        denied = List.copyOf(denied);
    }

    /** True when the node is under an allowed subtree and under no denied one. */
    public boolean covers(CallNumber node) {
        return allowed.stream().anyMatch(a -> a.contains(node)) && denied.stream().noneMatch(d -> d.contains(node));
    }

    /**
     * This scope with the information walls the reader is outside of taken out (S17 ruling 1): the one place a wall is applied, so every door
     * that asks {@link #covers} obeys it without knowing it exists. An allowed subtree inside a wall is dropped; a wall inside an allowed
     * subtree is denied like a DENY line; a wall that touches nothing the reader may reach leaves no trace. A walled node is then exactly a node
     * the reader holds no grant for, whatever role it came through (curator, administrator, system-admin): the same 404 by the same reads.
     * {@code walled} is the schema's walled_paths for this principal and point.
     */
    public CardScope walledOff(List<CallNumber> walled) {
        if (walled.isEmpty() || allowed.isEmpty()) {
            return this;
        }
        List<CallNumber> allow = allowed.stream().filter(a -> walled.stream().noneMatch(w -> w.contains(a))).toList();
        List<CallNumber> deny = new ArrayList<>(denied.stream().filter(d -> allow.stream().anyMatch(a -> a.contains(d))).toList());
        for (CallNumber w : walled) {
            if (allow.stream().anyMatch(a -> a.contains(w)) && deny.stream().noneMatch(d -> d.contains(w))) {
                deny.removeIf(w::contains);
                deny.add(w);
            }
        }
        return new CardScope(principalId, permission, asOf, identities, allow, allow.isEmpty() ? List.of() : deny);
    }

    /** True when nothing at all is reachable. */
    public boolean isEmpty() {
        return allowed.isEmpty();
    }
}
