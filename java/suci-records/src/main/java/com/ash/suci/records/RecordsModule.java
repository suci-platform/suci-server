// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records;

/** The module's identity, read by the server's wiring check. */
public final class RecordsModule {
    /** The Maven artifact of this module. */
    public static final String ARTIFACT = "suci-records";

    /** What the module is responsible for. */
    public static final String RESPONSIBILITY = "Retention, legal hold, disposition, workflow, attestation.";

    private RecordsModule() {
    }
}
