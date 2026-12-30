// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import org.opentest4j.TestAbortedException;

/**
 * A v10 timing probe that refused to judge: the machine was too loaded for its figures to decide either way. JUnit counts it as aborted, and
 * leakage v10 records it as SHARED, which never passes. {@code oneSided}: every measurement lay past the gate on the same side, so the probe
 * needs its own LIMITS line before the run may count (S16 ruling 6).
 */
public final class V10Shared extends TestAbortedException {

    private static final long serialVersionUID = 1L;

    private final boolean oneSided;

    public V10Shared(String sentence, boolean oneSided) {
        super(sentence);
        this.oneSided = oneSided;
    }

    public boolean oneSided() {
        return oneSided;
    }
}
