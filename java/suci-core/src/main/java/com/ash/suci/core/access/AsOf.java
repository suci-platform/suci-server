// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.access;

import java.time.Instant;
import java.util.Objects;

/**
 * A bitemporal point. {@code validAt}: the business date asked about ("who could read this on 31 March"). {@code knownAt}: what Sūci had
 * recorded by then (corrections made later are not seen). {@link #now()} is both at the current time.
 */
public record AsOf(Instant validAt, Instant knownAt) {

    public AsOf {
        Objects.requireNonNull(validAt, "validAt");
        Objects.requireNonNull(knownAt, "knownAt");
    }

    public static AsOf now() {
        Instant t = Instant.now();
        return new AsOf(t, t);
    }

    /** The given business date, as known now. */
    public static AsOf valid(Instant validAt) {
        return new AsOf(validAt, Instant.now());
    }
}
