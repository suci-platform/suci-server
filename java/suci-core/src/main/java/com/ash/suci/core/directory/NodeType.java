// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.directory;

/** The levels of the library: a Library holds Wings, a Wing holds Stacks (and Wings), a Stack holds Volumes (and Stacks). */
public enum NodeType {
    LIBRARY, WING, STACK, VOLUME;

    /** True when a node of this type may sit directly under {@code parent}. */
    public boolean mayBeUnder(NodeType parent) {
        return switch (this) {
            case LIBRARY -> false;
            case WING -> parent == LIBRARY || parent == WING;
            case STACK -> parent == WING || parent == STACK;
            case VOLUME -> parent == STACK;
        };
    }
}
