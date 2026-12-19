// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphProvider;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.tools.settings.SettingSpec;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

/** The default graph provider, {@code postgres}: the graph lives in the Card Catalog's own database, so it takes no options. */
public final class PgGraphProvider implements GraphProvider {

    public static final String NAME = "postgres";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<SettingSpec> settings() {
        return List.of();
    }

    @Override
    public GraphStore open(Map<String, String> options, DataSource catalog) {
        if (options != null && !options.isEmpty()) {
            throw new GraphException(GraphException.Kind.INVALID, "The postgres graph provider takes no options; unknown: " + options.keySet() + ".");
        }
        if (catalog == null) {
            throw new GraphException(GraphException.Kind.INVALID, "The postgres graph provider needs the catalog's connection pool.");
        }
        return new PgGraphStore(catalog);
    }
}
