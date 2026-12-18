// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.trust;

/** The module's identity, read by the server's wiring check. */
public final class TrustModule {
    /** The Maven artifact of this module. */
    public static final String ARTIFACT = "suci-trust";

    /** What the module is responsible for. */
    public static final String RESPONSIBILITY = "Answer Receipts (ML-DSA + Ed25519), the Merkle log, time-stamps, C2PA, the Time Machine.";

    private TrustModule() {
    }
}
