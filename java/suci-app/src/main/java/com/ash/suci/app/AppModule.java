// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

/** The module's identity, read by the server's wiring check. */
public final class AppModule {
    /** The Maven artifact of this module. */
    public static final String ARTIFACT = "suci-app";

    /** What the module is responsible for. */
    public static final String RESPONSIBILITY = "The server: REST (OpenAPI 3.1), events and wiring of every module.";

    private AppModule() {
    }
}
