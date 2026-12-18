// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

/** The module's identity, read by the server's wiring check. */
public final class PersistenceModule {
    /** The Maven artifact of this module. */
    public static final String ARTIFACT = "suci-persistence";

    /** What the module is responsible for. */
    public static final String RESPONSIBILITY = "All PostgreSQL code: pool, schema file, stores, PostgreSQL graph provider.";

    private PersistenceModule() {
    }
}
