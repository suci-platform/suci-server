// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import com.ash.suci.core.CallNumber;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A wall as wall.manage sees it: its code, state and the nodes it protects. Its insiders are read apart ({@link Walls#insiders}), only with
 * wall.manage or audit.read.
 */
public record Wall(UUID id, String code, WallState state, List<CallNumber> nodes, String createdBy, Instant createdAt) {
    public Wall {
        nodes = List.copyOf(nodes);
    }
}
