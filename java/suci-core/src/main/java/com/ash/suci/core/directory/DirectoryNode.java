// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.directory;

import com.ash.suci.core.CallNumber;
import java.time.Instant;
import java.util.UUID;

/** A node of the Directory, as stored in {@code suci.library_nodes}. */
public record DirectoryNode(UUID id, CallNumber callNumber, NodeType type, String displayName, Instant createdAt) {
}
