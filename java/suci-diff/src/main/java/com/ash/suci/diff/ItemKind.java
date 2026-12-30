// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

/**
 * What happened to an item between side a and side b ({@code edition_diff_items.kind}). ADDED has side b only, REMOVED side a only, CHANGED and
 * MOVED both. MOVED is for passages only: an equal hash outside the aligned sequence.
 */
public enum ItemKind {
    ADDED, REMOVED, CHANGED, MOVED;

    /** The kind seen from the other side: an addition is a removal the other way round. */
    public ItemKind mirror() {
        return switch (this) {
            case ADDED -> REMOVED;
            case REMOVED -> ADDED;
            default -> this;
        };
    }
}
