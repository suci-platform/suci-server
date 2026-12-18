// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

/** One open graph store: its capabilities, its reader and writer, its position. Thread-safe; one per Sūci Server node. */
public interface GraphStore extends AutoCloseable {

    String provider();

    GraphCapabilities capabilities();

    GraphReader reader();

    GraphWriter writer();

    /** How far this store has applied the graph outbox. */
    GraphPosition position();

    /** Removes every graph: the first step of a rebuild from Sūci Lake (switching provider, recovery). Refused unless {@code confirm} is the store's name. */
    void clear(String confirm);

    /** Reachable and usable now (for {@code /health/ready}). */
    boolean healthy();

    @Override
    void close();
}
