// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.access;

import com.ash.suci.core.CallNumber;
import java.time.Instant;
import java.util.UUID;

/** A role held by a principal over a subtree, for a business period. {@code id} is null until stored. */
public record RoleAssignment(UUID id, String principalId, String roleId, CallNumber scope, Instant validFrom, Instant validTo, String grantedBy) {
}
