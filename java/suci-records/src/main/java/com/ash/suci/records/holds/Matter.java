// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.holds;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A legal matter as hold.manage sees it: its code, state and scopes. Its title stays sealed and is opened only on its own page. */
public record Matter(UUID id, String code, MatterState state, List<MatterScope> scopes, String openedBy, Instant openedAt, Instant releasedAt) {
    public Matter {
        scopes = List.copyOf(scopes);
    }
}
