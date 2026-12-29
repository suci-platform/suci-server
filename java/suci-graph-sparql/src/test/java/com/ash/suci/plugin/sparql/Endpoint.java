// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import java.net.URI;

/** A SPARQL store the plugin's tests run against, in this process on loopback: the mini endpoint, or Fuseki with {@code -Pfuseki}. */
interface Endpoint extends AutoCloseable {

    URI query();

    URI update();

    /** Requests received so far, or -1 when the store does not say. */
    int requests();

    @Override
    void close();
}
