// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import com.ash.suci.graph.spi.GraphProvider;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.tools.settings.SettingSpec;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

/**
 * The {@code sparql} graph provider (Sprint 12, owner decision 1): any store that speaks the SPARQL 1.1 protocol, query and update, certified
 * on Apache Jena Fuseki. A graph plugin: put {@code plugins/sparql/} in {@code graph.plugins-dir}, pin it with {@code graph.plugin-sha256},
 * and set {@code graph.provider: sparql} with its options ({@link SparqlSettings#SPECS}). It needs nothing from the server beyond what the
 * plugin class loader shows (the graph SPI, the settings package) and nothing beyond the JDK.
 *
 * <pre>
 * graph:
 *   provider: sparql
 *   plugins-dir: /opt/suci/plugins
 *   plugin-sha256: 3f1c...                      # sha256sum *.jar | sha256sum, in plugins/sparql
 *   options:
 *     query-endpoint: https://store.bank.example:3030/suci/query
 *     update-endpoint: https://store.bank.example:3030/suci/update
 *     username: suci
 *     password: ${SUCI_GRAPH_PASSWORD}       # a placeholder, never the secret itself
 *     log-retention-days: 7
 * </pre>
 */
public final class SparqlProvider implements GraphProvider {

    public static final String NAME = "sparql";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<SettingSpec> settings() {
        return SparqlSettings.SPECS;
    }

    /** Opens the store; the catalogue's pool is not used (the store keeps its own position). Nothing is sent until the first call. */
    @Override
    public GraphStore open(Map<String, String> options, DataSource catalog) {
        return new SparqlStore(SparqlSettings.of(options));
    }
}
