// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.keys;

/** A node's encryption policy, inherited down the tree; ordered from loosest to strictest. */
public enum EncryptionMode {
    NONE, OPTIONAL, REQUIRED;

    public boolean looserThan(EncryptionMode other) {
        return compareTo(other) < 0;
    }
}
