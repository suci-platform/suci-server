// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import org.opentest4j.TestAbortedException;

/**
 * A timing probe that refused to judge: the machine was too loaded for its figures to decide either way. JUnit counts it as aborted (so a
 * shared build machine does not fail the build on noise), and leakage v7 records it as SHARED, which never passes the gate.
 */
public final class MachineShared extends TestAbortedException {

    private static final long serialVersionUID = 1L;

    /** Every measurement lay past the gate on the same side: a shift the load only kept from being judged (S13 review item 5). */
    private final boolean oneSided;

    public MachineShared(String sentence) {
        this(sentence, false);
    }

    public MachineShared(String sentence, boolean oneSided) {
        super(sentence);
        this.oneSided = oneSided;
    }

    public boolean oneSided() {
        return oneSided;
    }
}
