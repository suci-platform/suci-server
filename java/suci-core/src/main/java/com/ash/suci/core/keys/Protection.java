// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.keys;

/** How one Edition is stored: decided at publish, signed with it, never changed. */
public enum Protection {
    /** Encrypted with its own data key: can be crypto-shredded. */
    ENVELOPE,
    /** No data key (storage encryption still applies): cannot be crypto-shredded. */
    NONE
}
