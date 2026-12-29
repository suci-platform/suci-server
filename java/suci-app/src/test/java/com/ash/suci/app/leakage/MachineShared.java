// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import org.opentest4j.TestAbortedException;

/**
 * A timing probe that refused to judge: the machine was too loaded for its figures to decide either way. JUnit counts it as aborted (so a
 * shared build machine does not fail the build on noise), and leakage v7 records it as SHARED, which never passes the gate.
 */
public final class MachineShared extends TestAbortedException {

    private static final long serialVersionUID = 1L;

    public MachineShared(String sentence) {
        super(sentence);
    }
}
