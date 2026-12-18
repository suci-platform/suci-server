// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

/** The module's identity, read by the server's wiring check. */
public final class ShelvesModule {
    /** The Maven artifact of this module. */
    public static final String ARTIFACT = "suci-shelves";

    /** What the module is responsible for. */
    public static final String RESPONSIBILITY = "Shelves, Reading Rooms, Study Tables, the Exam Room.";

    private ShelvesModule() {
    }
}
