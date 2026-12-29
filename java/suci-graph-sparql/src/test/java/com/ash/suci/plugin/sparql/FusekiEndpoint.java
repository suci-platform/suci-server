// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import java.net.URI;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.sparql.core.DatasetGraphFactory;

/**
 * Apache Jena Fuseki embedded in this process, on loopback, on a free port, over an in-memory transactional dataset: the store the plugin is
 * certified on (owner decision 1). Compiled only with {@code -Pfuseki} (jena-fuseki-main, test scope, never shipped).
 */
final class FusekiEndpoint implements Endpoint {

    private final FusekiServer server;

    FusekiEndpoint() {
        server = FusekiServer.create().loopback(true).port(0).add("/ds", DatasetGraphFactory.createTxnMem()).build().start();
    }

    @Override
    public URI query() {
        return URI.create("http://127.0.0.1:" + server.getHttpPort() + "/ds/query");
    }

    @Override
    public URI update() {
        return URI.create("http://127.0.0.1:" + server.getHttpPort() + "/ds/update");
    }

    /** Fuseki does not count requests for the test. */
    @Override
    public int requests() {
        return -1;
    }

    @Override
    public void close() {
        server.stop();
    }
}
