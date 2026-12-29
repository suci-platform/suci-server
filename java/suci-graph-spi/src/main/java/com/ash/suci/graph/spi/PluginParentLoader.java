// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import java.io.IOException;
import java.net.URL;
import java.util.Enumeration;
import java.util.List;

/**
 * The parent of every graph plugin's class loader (Sprint 12): it shows a plugin the JDK and the few server packages a provider is written
 * against, and nothing else of the server's class path. So a plugin that brings its own Netty, Jackson or HTTP client gets its own copy and
 * never the server's, and two plugins never meet.
 *
 * <p>Shown: the JDK (the platform class loader); the graph SPI and its model ({@code com.ash.suci.graph.*}); the settings package its
 * {@link GraphProvider#settings()} returns ({@code com.ash.suci.tools.settings.*}); and {@code com.ash.suci.core.CallNumber} with its
 * exception, which {@link GraphScope} carries. A class or resource of any other package is not found here, so the plugin's own loader looks in
 * the plugin's jars.
 *
 * <p>This isolates libraries, not trust. Java 25 has no security manager, so a plugin runs with the server's rights: what it may load is
 * pinned by {@code graph.plugin-sha256}, not by this loader.
 */
final class PluginParentLoader extends ClassLoader {

    /** Package prefixes (with the trailing dot) and exact class names the plugin may resolve from the server. */
    static final List<String> PACKAGES = List.of("com.ash.suci.graph.", "com.ash.suci.tools.settings.");
    static final List<String> CLASSES = List.of("com.ash.suci.core.CallNumber", "com.ash.suci.core.CallNumberException");

    private final ClassLoader server;

    PluginParentLoader(ClassLoader server) {
        super("graph-plugin-parent", ClassLoader.getPlatformClassLoader());
        this.server = server;
    }

    static boolean shown(String className) {
        for (String c : CLASSES) {
            if (className.equals(c) || className.startsWith(c + "$")) {
                return true;
            }
        }
        for (String p : PACKAGES) {
            if (className.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    /** A resource path ({@code com/ash/suci/graph/spi/GraphProvider.class}) of a shown class or package. Service files are never shown. */
    static boolean shownResource(String path) {
        if (path == null || path.startsWith("META-INF/")) {
            return false;
        }
        String name = path.endsWith(".class") ? path.substring(0, path.length() - ".class".length()) : path;
        return shown(name.replace('/', '.'));
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (shown(name)) {
            return server.loadClass(name);
        }
        return super.loadClass(name, resolve);           // the platform loader: the JDK, nothing else
    }

    @Override
    public URL getResource(String name) {
        return shownResource(name) ? server.getResource(name) : super.getResource(name);
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        return shownResource(name) ? server.getResources(name) : super.getResources(name);
    }
}
