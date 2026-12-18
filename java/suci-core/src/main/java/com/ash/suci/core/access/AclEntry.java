// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.access;

import com.ash.suci.core.CallNumber;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * One line of a Library Card: a principal (user, group or agent) is allowed or denied a permission on a node and its subtree, for a
 * business period [{@code validFrom}, {@code validTo}) ({@code validTo} null: open). {@code id} is null until stored.
 */
public record AclEntry(UUID id, CallNumber node, String principalId, Permission permission, Effect effect, Instant validFrom, Instant validTo,
                       String grantedBy, String reason) {

    public AclEntry {
        Objects.requireNonNull(node, "node");
        Objects.requireNonNull(permission, "permission");
        Objects.requireNonNull(effect, "effect");
        Objects.requireNonNull(validFrom, "validFrom");
        if (principalId == null || principalId.isBlank() || grantedBy == null || grantedBy.isBlank()) {
            throw new AccessException("a principal and a granter are required");
        }
        if (validTo != null && !validTo.isAfter(validFrom)) {
            throw new AccessException("validTo must be after validFrom");
        }
    }

    public static AclEntry of(CallNumber node, String principalId, Permission permission, Effect effect, Instant validFrom, String grantedBy, String reason) {
        return new AclEntry(null, node, principalId, permission, effect, validFrom, null, grantedBy, reason);
    }
}
