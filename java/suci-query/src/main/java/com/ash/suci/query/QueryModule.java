// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.query;

/** The module's identity, read by the server's wiring check. */
public final class QueryModule {
    /** The Maven artifact of this module. */
    public static final String ARTIFACT = "suci-query";

    /** What the module is responsible for. */
    public static final String RESPONSIBILITY = "The hybrid router, reciprocal rank fusion, claim-level grounding.";

    private QueryModule() {
    }
}
