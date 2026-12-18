// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.cluster;

import java.time.Instant;

/**
 * A held lease. {@code fencingToken} only grows across holders: a writer passes it with each write, and a write carrying an older token is
 * refused, so a paused or partitioned former holder cannot corrupt what the new holder does.
 */
public record Lease(String name, String holder, long fencingToken, Instant expiresAt) {
}
