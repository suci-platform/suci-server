// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core;

/** The module's identity, read by the server's wiring check. */
public final class CoreModule {
    /** The Maven artifact of this module. */
    public static final String ARTIFACT = "suci-core";

    /** What the module is responsible for. */
    public static final String RESPONSIBILITY = "Call Numbers (LDAP DN in ltree), the Library Card, bitemporal ACLs, ethical walls.";

    private CoreModule() {
    }
}
