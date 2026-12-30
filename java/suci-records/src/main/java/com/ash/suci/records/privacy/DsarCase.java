// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import java.time.Instant;
import java.util.UUID;

/** A DSAR case's own state. Its page shows no time taken and no count of Editions read; the subject stays sealed. */
public record DsarCase(UUID id, DsarState state, String openedBy, Instant proposedAt, Instant openedAt, Instant expiresAt, Instant closedAt) {
}
