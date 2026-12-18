// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.access;

/**
 * What a Library Card grants on a node and its subtree. Ordered: each includes the ones before it. So an ALLOW of a permission grants
 * it and everything below it, and a DENY of a permission refuses it and everything above it (no READ means no WRITE either).
 */
public enum Permission {
    READ, WRITE, CURATE, ADMIN;

    /** True when holding this permission also gives {@code other}. */
    public boolean includes(Permission other) {
        return compareTo(other) >= 0;
    }
}
