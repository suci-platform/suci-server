// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Finds the graph provider named in {@code suci.yaml}: on the class path (the PostgreSQL provider ships with the server), or as a
 * <b>plugin</b> in the plugins folder ({@code graph.plugins-dir}). A plugin is a folder (or a single jar) holding the provider's jar and
 * its libraries, e.g. {@code plugins/neo4j/*.jar}; each plugin gets its own class loader, so its driver libraries never meet the server's
 * or another plugin's. The plugin's jar names its {@link GraphProvider} in {@code META-INF/services/com.ash.suci.graph.spi.GraphProvider}.
 * The server does not need rebuilding to add one.
 */
public final class GraphProviders {

    private GraphProviders() {
    }

    /** The providers on the class path and in {@code pluginsDir} (null: the class path only), by name. */
    public static TreeMap<String, GraphProvider> all(Path pluginsDir) {
        TreeMap<String, GraphProvider> out = new TreeMap<>();
        for (ClassLoader cl : loaders(pluginsDir)) {
            for (ServiceLoader.Provider<GraphProvider> sp : ServiceLoader.load(GraphProvider.class, cl).stream().toList()) {
                GraphProvider p = sp.get();
                GraphProvider before = out.putIfAbsent(p.name(), p);
                if (before != null && before.getClass() != p.getClass()) {
                    throw new GraphException(GraphException.Kind.INVALID, "two graph providers are named '" + p.name() + "': "
                            + before.getClass().getName() + " and " + p.getClass().getName());
                }
            }
        }
        return out;
    }

    /** The provider called {@code name}. */
    public static GraphProvider named(String name, Path pluginsDir) {
        TreeMap<String, GraphProvider> all = all(pluginsDir);
        GraphProvider p = all.get(name);
        if (p == null) {
            throw new GraphException(GraphException.Kind.INVALID, "no graph provider '" + name + "'; available: " + all.keySet()
                    + (pluginsDir == null ? " (no plugins folder set)" : " (plugins folder " + pluginsDir + ")"));
        }
        return p;
    }

    private static List<ClassLoader> loaders(Path pluginsDir) {
        List<ClassLoader> out = new ArrayList<>();
        out.add(GraphProvider.class.getClassLoader());
        if (pluginsDir == null) {
            return out;
        }
        if (!Files.isDirectory(pluginsDir)) {
            throw new GraphException(GraphException.Kind.INVALID, "the plugins folder does not exist: " + pluginsDir);
        }
        try (Stream<Path> entries = Files.list(pluginsDir)) {
            for (Path e : entries.sorted().toList()) {
                List<URL> jars = new ArrayList<>();
                if (Files.isDirectory(e)) {
                    try (Stream<Path> inside = Files.list(e)) {
                        for (Path j : inside.filter(GraphProviders::isJar).sorted().toList()) {
                            jars.add(url(j));
                        }
                    }
                } else if (isJar(e)) {
                    jars.add(url(e));
                }
                if (!jars.isEmpty()) {
                    // parent: the SPI's loader, so the plugin shares the SPI types and nothing else of the server
                    out.add(new URLClassLoader("graph-plugin:" + e.getFileName(), jars.toArray(URL[]::new), GraphProvider.class.getClassLoader()));
                }
            }
        } catch (IOException ex) {
            throw new GraphException(GraphException.Kind.INVALID, "cannot read the plugins folder " + pluginsDir + ": " + ex.getMessage(), ex);
        }
        return out;
    }

    private static boolean isJar(Path p) {
        return Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar");
    }

    private static URL url(Path p) {
        try {
            return p.toUri().toURL();
        } catch (MalformedURLException e) {
            throw new IllegalStateException(e);
        }
    }
}
