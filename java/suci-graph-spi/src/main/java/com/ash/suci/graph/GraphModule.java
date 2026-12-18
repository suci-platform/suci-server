// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph;

/** The module's identity, read by the server's wiring check. */
public final class GraphModule {
    /** The Maven artifact of this module. */
    public static final String ARTIFACT = "suci-graph-spi";

    /** What the module is responsible for. */
    public static final String RESPONSIBILITY = "The Graph SPI and its Oxigraph adapter; the per-hop ACL SPARQL rewriter.";

    private GraphModule() {
    }
}
