// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

/** The module's identity, read by the server's wiring check. */
public final class BundledModule {
    /** The Maven artifact of this module. */
    public static final String ARTIFACT = "suci-llm-bundled";

    /** What the module is responsible for. */
    public static final String RESPONSIBILITY = "The bundled language model: its runtime as a child process, its pinned pieces, the provider kind bundled.";

    private BundledModule() {
    }
}
