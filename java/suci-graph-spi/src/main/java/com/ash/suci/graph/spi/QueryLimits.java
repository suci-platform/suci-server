// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import java.time.Duration;

/** Limits every query carries; a provider stops at them and reports {@link Solutions#truncated()}. */
public record QueryLimits(long maxRows, Duration timeout) {
    public static final QueryLimits DEFAULT = new QueryLimits(10_000, Duration.ofSeconds(30));
}
