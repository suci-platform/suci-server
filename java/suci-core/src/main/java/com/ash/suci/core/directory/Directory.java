// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.directory;

import com.ash.suci.core.CallNumber;
import java.util.List;
import java.util.Optional;

/**
 * The Directory (F-DIR-01): what is stored, not how. A node is added under an existing parent of a type that may hold it; a Library is
 * the only root. Implemented in {@code suci-persistence} on PostgreSQL; every implementation is safe on every cluster node at once.
 */
public interface Directory {

    /** Adds a node. Refused ({@link DirectoryException}): an existing Call Number, a missing parent, a type that may not sit under its parent. */
    DirectoryNode add(CallNumber cn, NodeType type, String displayName);

    /** The node at a Call Number. */
    Optional<DirectoryNode> find(CallNumber cn);

    /** The node and everything under it, root first. */
    List<DirectoryNode> subtree(CallNumber cn);

    /** The nodes directly under a node. */
    List<DirectoryNode> children(CallNumber cn);
}
