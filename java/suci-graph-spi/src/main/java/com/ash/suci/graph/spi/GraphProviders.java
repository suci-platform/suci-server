// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.ServiceLoader;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Finds the graph provider named in {@code suci.yaml}: on the class path (the PostgreSQL provider ships with the server), or as a
 * <b>plugin</b> in the plugins folder ({@code graph.plugins-dir}). A plugin is a folder (or a single jar) holding the provider's jar and
 * its libraries, e.g. {@code plugins/sparql/*.jar}. The plugin's jar names its {@link GraphProvider} in
 * {@code META-INF/services/com.ash.suci.graph.spi.GraphProvider}. The server does not need rebuilding to add one.
 *
 * <p><b>Isolation (Sprint 12).</b> Each plugin gets its own class loader, whose parent shows it only the JDK, the graph SPI, the settings
 * package and the Call Number ({@link PluginParentLoader}): never the server's Netty, Jackson or anything else on its class path. So a
 * plugin's libraries never meet the server's or another plugin's.
 *
 * <p><b>Pinning.</b> With {@code graph.plugin-sha256} set, only the plugin whose digest ({@link #pluginSha256}) matches is loaded; the
 * others in the folder are not opened at all, so none of their code runs, and if none matches the server refuses to start the store. The
 * class loader isolates libraries, not trust: Java 25 has no security manager, and the digest is what says which code runs.
 */
public final class GraphProviders {

    private GraphProviders() {
    }

    /** The providers on the class path and in {@code pluginsDir} (null: the class path only), by name. */
    public static TreeMap<String, GraphProvider> all(Path pluginsDir) {
        return all(pluginsDir, null);
    }

    /**
     * The providers on the class path and in {@code pluginsDir}, by name; with {@code pluginSha256} set, only the plugin with that digest is
     * loaded from the folder, and none matching is refused.
     */
    public static TreeMap<String, GraphProvider> all(Path pluginsDir, String pluginSha256) {
        TreeMap<String, GraphProvider> out = new TreeMap<>();
        for (ClassLoader cl : loaders(pluginsDir, pluginSha256)) {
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
        return named(name, pluginsDir, null);
    }

    /** The provider called {@code name}, from the class path or the plugin {@code pluginSha256} pins (null: any plugin in the folder). */
    public static GraphProvider named(String name, Path pluginsDir, String pluginSha256) {
        TreeMap<String, GraphProvider> all = all(pluginsDir, pluginSha256);
        GraphProvider p = all.get(name);
        if (p == null) {
            throw new GraphException(GraphException.Kind.INVALID, "no graph provider '" + name + "'; available: " + all.keySet()
                    + (pluginsDir == null ? " (no plugins folder set)" : " (plugins folder " + pluginsDir + ")"));
        }
        return p;
    }

    /**
     * A plugin's digest, as {@code graph.plugin-sha256} gives it (lower-case hex). For a single jar, the jar's SHA-256. For a folder, the
     * SHA-256 of the lines {@code <jar's sha256>  <jar's file name>\n}, one per jar in file-name order: what {@code sha256sum *.jar | sha256sum}
     * prints in that folder (with {@code LC_ALL=C}), on any system.
     */
    public static String pluginSha256(Path plugin) {
        try {
            if (isJar(plugin)) {
                return sha256(plugin);
            }
            if (!Files.isDirectory(plugin)) {
                throw new GraphException(GraphException.Kind.INVALID, "A graph plugin is a jar or a folder of jars: " + plugin.getFileName() + ".");
            }
            StringBuilder lines = new StringBuilder();
            for (Path j : jars(plugin)) {
                lines.append(sha256(j)).append("  ").append(j.getFileName()).append('\n');
            }
            return HexFormat.of().formatHex(digest().digest(lines.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new GraphException(GraphException.Kind.INVALID, "The graph plugin " + plugin.getFileName() + " cannot be read.", e);
        }
    }

    private static List<ClassLoader> loaders(Path pluginsDir, String pluginSha256) {
        List<ClassLoader> out = new ArrayList<>();
        out.add(GraphProvider.class.getClassLoader());
        String pinned = pluginSha256 == null || pluginSha256.isBlank() ? null : pluginSha256.trim().toLowerCase(Locale.ROOT);
        if (pinned != null && !pinned.matches("[0-9a-f]{64}")) {
            throw new GraphException(GraphException.Kind.INVALID, "graph.plugin-sha256 must be 64 hexadecimal characters.");
        }
        if (pluginsDir == null) {
            if (pinned != null) {
                throw new GraphException(GraphException.Kind.INVALID, "graph.plugin-sha256 is set, but graph.plugins-dir is not.");
            }
            return out;
        }
        if (!Files.isDirectory(pluginsDir)) {
            throw new GraphException(GraphException.Kind.INVALID, "the plugins folder does not exist: " + pluginsDir);
        }
        ClassLoader parent = new PluginParentLoader(GraphProvider.class.getClassLoader());
        boolean matched = false;
        try (Stream<Path> entries = Files.list(pluginsDir)) {
            for (Path e : entries.sorted().toList()) {
                List<URL> jars = new ArrayList<>();
                if (Files.isDirectory(e)) {
                    for (Path j : jars(e)) {
                        jars.add(url(j));
                    }
                } else if (isJar(e)) {
                    jars.add(url(e));
                }
                if (jars.isEmpty()) {
                    continue;
                }
                if (pinned != null) {
                    if (!pinned.equals(pluginSha256(e))) {
                        continue;                            // not the pinned plugin: never opened, so none of its code runs
                    }
                    matched = true;
                }
                out.add(new URLClassLoader("graph-plugin:" + e.getFileName(), jars.toArray(URL[]::new), parent));
            }
        } catch (IOException ex) {
            throw new GraphException(GraphException.Kind.INVALID, "cannot read the plugins folder " + pluginsDir + ": " + ex.getMessage(), ex);
        }
        if (pinned != null && !matched) {
            throw new GraphException(GraphException.Kind.INVALID, "No graph plugin in " + pluginsDir + " matches graph.plugin-sha256, so none is loaded.");
        }
        return out;
    }

    private static List<Path> jars(Path folder) throws IOException {
        try (Stream<Path> inside = Files.list(folder)) {
            return inside.filter(GraphProviders::isJar).sorted((a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString())).toList();
        }
    }

    private static boolean isJar(Path p) {
        return Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar");
    }

    private static String sha256(Path file) throws IOException {
        MessageDigest md = digest();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1 << 16];
            for (int n = in.read(buf); n >= 0; n = in.read(buf)) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static URL url(Path p) {
        try {
            return p.toUri().toURL();
        } catch (MalformedURLException e) {
            throw new IllegalStateException(e);
        }
    }
}
