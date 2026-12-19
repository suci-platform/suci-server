// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ml.client;

/** The module's identity, read by the server's wiring check. */
public final class MlClientModule {
    /** The Maven artifact of this module. */
    public static final String ARTIFACT = "suci-ml-client";

    /** What the module is responsible for. */
    public static final String RESPONSIBILITY = "The gRPC client of the stateless ML workers (suci-ml).";

    private MlClientModule() {
    }
}
