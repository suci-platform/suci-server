// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import com.ash.suci.tools.settings.SettingSpec;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

/**
 * A graph store implementation, found with {@link java.util.ServiceLoader} and chosen in {@code suci.yaml}:
 *
 * <pre>
 * graph:
 *   provider: postgres          # postgres (default) | neptune | oxigraph | graphdb | ...
 *   options:                    # the provider's own settings, checked against settings()
 *     endpoint: https://my-cluster.cluster-xyz.eu-central-1.neptune.amazonaws.com:8182
 *     region: eu-central-1
 * </pre>
 *
 * <p>Switching provider: build the new store, rebuild it from Sūci Lake (every Edition graph is kept there) and the domain-graph
 * history, check it with the conformance kit, then change {@code provider} and restart the nodes one by one. Nothing outside the
 * graph store changes. A provider must pass the graph conformance kit (the same answers as the PostgreSQL provider for every case its
 * capabilities allow) and the leakage suite before it is listed as supported.
 */
public interface GraphProvider {

    /** The name used in {@code suci.yaml}: lower case, e.g. {@code postgres}. */
    String name();

    /** The options this provider reads; unknown options are refused, secrets are marked. */
    List<SettingSpec> settings();

    /**
     * Opens the store. {@code catalog} is the Card Catalog's pool (schema {@code suci}): the PostgreSQL provider stores the graph there;
     * other providers use it only for their bookkeeping, if at all.
     */
    GraphStore open(Map<String, String> options, DataSource catalog);
}
