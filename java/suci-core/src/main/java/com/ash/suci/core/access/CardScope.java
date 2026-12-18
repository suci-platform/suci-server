// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.access;

import com.ash.suci.core.CallNumber;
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

    /** True when nothing at all is reachable. */
    public boolean isEmpty() {
        return allowed.isEmpty();
    }
}
