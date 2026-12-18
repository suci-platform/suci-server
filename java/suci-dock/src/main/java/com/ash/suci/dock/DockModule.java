// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock;

/** The module's identity, read by the server's wiring check. */
public final class DockModule {
    /** The Maven artifact of this module. */
    public static final String ARTIFACT = "suci-dock";

    /** What the module is responsible for. */
    public static final String RESPONSIBILITY = "The ingestion saga (outbox), Tier 1 extraction, Editions written to Sūci Lake.";

    private DockModule() {
    }
}
