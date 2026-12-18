// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import java.util.List;
import java.util.ServiceLoader;

/** Finds the provider named in {@code suci.yaml}. */
public final class GraphProviders {

    private GraphProviders() {
    }

    public static List<String> available() {
        return ServiceLoader.load(GraphProvider.class).stream().map(p -> p.get().name()).sorted().toList();
    }

    public static GraphProvider named(String name) {
        return ServiceLoader.load(GraphProvider.class).stream().map(ServiceLoader.Provider::get)
                .filter(p -> p.name().equals(name)).findFirst()
                .orElseThrow(() -> new GraphException(GraphException.Kind.INVALID,
                        "no graph provider '" + name + "' on the class path; available: " + available()));
    }
}
