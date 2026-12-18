// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import java.util.List;

/**
 * Applies changes. Only the holder of the {@code graph-writer} lease writes to a store that is not in the catalog's transaction, so
 * changes arrive in position order; {@code fencingToken} is the lease's token, and a provider refuses a token older than the newest it
 * has seen (a paused former holder cannot write, §8.16).
 */
public interface GraphWriter {

    /** Applies the changes in order, all or none, and records {@code upTo} as the store's position. Changes already applied are skipped. */
    GraphPosition apply(List<GraphChange> changes, GraphPosition upTo, long fencingToken);
}
