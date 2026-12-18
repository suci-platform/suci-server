// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.cluster;

import java.time.Instant;

/** One Sūci server in the cluster, as the shared database sees it. */
public record Member(String nodeId, String address, String version, Instant startedAt, Instant heartbeatAt, boolean ready) {
}
