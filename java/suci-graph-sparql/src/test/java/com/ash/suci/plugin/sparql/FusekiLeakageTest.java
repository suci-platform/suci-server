// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

/** The leakage expectations against the plugin on Apache Jena Fuseki, embedded on loopback. */
class FusekiLeakageTest extends LeakageExpectations {

    @Override
    Endpoint endpoint() {
        return new FusekiEndpoint();
    }
}
