// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

/**
 * How far the store has applied the graph outbox. A write returns the position it reached; a reader that must see its own writes waits
 * until the store's position is at least that one (§8.16, read your writes).
 */
public record GraphPosition(long value) implements Comparable<GraphPosition> {
    public static final GraphPosition ZERO = new GraphPosition(0);

    @Override
    public int compareTo(GraphPosition o) {
        return Long.compare(value, o.value);
    }
}
