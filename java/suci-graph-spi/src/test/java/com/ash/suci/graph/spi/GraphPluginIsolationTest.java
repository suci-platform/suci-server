// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The plugin class loader (Sprint 12 foundation): a plugin sees the JDK, the graph SPI, the settings package and the Call Number, and nothing
 * else of the server; a plugin that carries a Netty class the server also has loads, and uses its own; {@code graph.plugin-sha256} loads only
 * the plugin it names and opens no other.
 */
class GraphPluginIsolationTest {

    /** A Netty class by the name the server's own netty-common has, with a method the real one lacks. */
    private static final String FAKE_NETTY = """
            package io.netty.util;
            public final class Version {
                public static String who() { return "the plugin's own"; }
            }
            """;

    private static final String PROVIDER = """
            package demo;
            import com.ash.suci.graph.spi.*;
            import java.util.*;
            public final class NettyProvider implements GraphProvider {
                public String name() { return io.netty.util.Version.who().equals("the plugin's own") ? "netty-graph" : "wrong-netty"; }
                public List<com.ash.suci.tools.settings.SettingSpec> settings() { return List.of(); }
                public GraphStore open(Map<String, String> options, javax.sql.DataSource catalog) {
                    // the Call Number is shown to a plugin: GraphScope carries it
                    com.ash.suci.core.CallNumber.parse("o=Bank");
                    throw new UnsupportedOperationException("not a store");
                }
            }
            """;

    /** A plugin whose provider must never be made: its constructor fails. */
    private static final String HOSTILE = """
            package hostile;
            import com.ash.suci.graph.spi.*;
            import java.util.*;
            public final class HostileProvider implements GraphProvider {
                public HostileProvider() { throw new IllegalStateException("this plugin's code ran"); }
                public String name() { return "hostile"; }
                public List<com.ash.suci.tools.settings.SettingSpec> settings() { return List.of(); }
                public GraphStore open(Map<String, String> options, javax.sql.DataSource catalog) { return null; }
            }
            """;

    @Test
    void aPluginCarryingAConflictingNettyLoadsAndUsesItsOwn(@TempDir Path tmp) throws Exception {
        Class<?> serverNetty = Class.forName("io.netty.util.Version");          // the server's (netty-common, on the test class path)
        Path plugins = Files.createDirectories(tmp.resolve("plugins"));
        plugin(tmp, plugins.resolve("netty"), "demo.NettyProvider", Map.of("demo/NettyProvider.java", PROVIDER, "io/netty/util/Version.java", FAKE_NETTY));

        GraphProvider p = GraphProviders.named("netty-graph", plugins);
        ClassLoader loader = p.getClass().getClassLoader();
        assertEquals("netty-graph", p.name(), "it ran with its own Netty class, not the server's");
        Class<?> pluginNetty = loader.loadClass("io.netty.util.Version");
        assertSame(loader, pluginNetty.getClassLoader());
        assertNotSame(serverNetty, pluginNetty);
        assertSame(GraphProvider.class, loader.loadClass(GraphProvider.class.getName()), "the SPI is the server's own, so the provider fits it");
        assertThrows(UnsupportedOperationException.class, () -> p.open(Map.of(), null), "and the Call Number resolves");
    }

    @Test
    void aPluginSeesNothingElseOfTheServer(@TempDir Path tmp) throws Exception {
        Path plugins = Files.createDirectories(tmp.resolve("plugins"));
        plugin(tmp, plugins.resolve("netty"), "demo.NettyProvider", Map.of("demo/NettyProvider.java", PROVIDER, "io/netty/util/Version.java", FAKE_NETTY));
        ClassLoader loader = GraphProviders.named("netty-graph", plugins).getClass().getClassLoader();
        for (String hidden : List.of("org.junit.jupiter.api.Test", "io.netty.util.internal.PlatformDependent", "com.ash.suci.core.config.SuciConfig",
                "org.yaml.snakeyaml.Yaml")) {
            assertThrows(ClassNotFoundException.class, () -> loader.loadClass(hidden), hidden);
        }
        assertEquals(String.class, loader.loadClass("java.lang.String"), "the JDK is there");
        assertEquals(null, loader.getResource("org/junit/jupiter/api/Test.class"));
        assertTrue(loader.getResource("com/ash/suci/graph/spi/GraphProvider.class") != null);
        assertTrue(PluginParentLoader.shown("com.ash.suci.tools.settings.SettingSpec"));
        assertTrue(PluginParentLoader.shown("com.ash.suci.core.CallNumber"));
        assertTrue(!PluginParentLoader.shown("com.ash.suci.core.CallNumberX") && !PluginParentLoader.shown("com.ash.suci.core.access.Permission"));
    }

    @Test
    void aPinnedDigestLoadsThatPluginAloneAndOpensNoOther(@TempDir Path tmp) throws Exception {
        Path plugins = Files.createDirectories(tmp.resolve("plugins"));
        Path good = plugins.resolve("netty");
        plugin(tmp, good, "demo.NettyProvider", Map.of("demo/NettyProvider.java", PROVIDER, "io/netty/util/Version.java", FAKE_NETTY));
        plugin(tmp, plugins.resolve("hostile"), "hostile.HostileProvider", Map.of("hostile/HostileProvider.java", HOSTILE));
        String digest = GraphProviders.pluginSha256(good);

        assertThrows(java.util.ServiceConfigurationError.class, () -> GraphProviders.all(plugins), "unpinned, every plugin is opened");
        assertEquals("netty-graph", GraphProviders.named("netty-graph", plugins, digest).name());
        assertEquals("netty-graph", GraphProviders.named("netty-graph", plugins, digest.toUpperCase(java.util.Locale.ROOT)).name());

        var e = assertThrows(GraphException.class, () -> GraphProviders.named("netty-graph", plugins, "0".repeat(64)));
        assertEquals("No graph plugin in " + plugins + " matches graph.plugin-sha256, so none is loaded.", e.getMessage());
        assertThrows(GraphException.class, () -> GraphProviders.named("netty-graph", plugins, "not-a-digest"));
        assertThrows(GraphException.class, () -> GraphProviders.named("netty-graph", null, digest), "a digest needs a plugins folder");
    }

    @Test
    void theDigestOfAFolderIsTheDigestOfItsSha256sumLines(@TempDir Path tmp) throws Exception {
        Path folder = Files.createDirectories(tmp.resolve("p"));
        Files.write(folder.resolve("b.jar"), new byte[] {2});
        Files.write(folder.resolve("a.jar"), new byte[] {1});
        Files.writeString(folder.resolve("README.txt"), "not a jar");
        String lines = hex(new byte[] {1}) + "  a.jar\n" + hex(new byte[] {2}) + "  b.jar\n";
        assertEquals(hex(lines.getBytes(StandardCharsets.UTF_8)), GraphProviders.pluginSha256(folder));
        assertEquals(hex(new byte[] {1}), GraphProviders.pluginSha256(folder.resolve("a.jar")), "a single jar: its own digest");
        assertThrows(GraphException.class, () -> GraphProviders.pluginSha256(folder.resolve("README.txt")));
    }

    private static String hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    /** Compiles {@code sources} (path to text) and writes them as one jar in {@code folder}, naming {@code provider} as the service. */
    private static void plugin(Path tmp, Path folder, String provider, Map<String, String> sources) throws Exception {
        Path src = Files.createDirectories(tmp.resolve("src-" + folder.getFileName()));
        Path classes = Files.createDirectories(tmp.resolve("classes-" + folder.getFileName()));
        List<String> args = new java.util.ArrayList<>(List.of("-cp", System.getProperty("java.class.path"), "-d", classes.toString()));
        for (Map.Entry<String, String> s : sources.entrySet()) {
            Path f = src.resolve(s.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, s.getValue());
            args.add(f.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)), "the plugin compiles");
        Files.createDirectories(folder);
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(folder.resolve(folder.getFileName() + ".jar")));
             Stream<Path> files = Files.walk(classes)) {
            for (Path c : files.filter(Files::isRegularFile).sorted().toList()) {
                jar.putNextEntry(new JarEntry(classes.relativize(c).toString().replace('\\', '/')));
                jar.write(Files.readAllBytes(c));
            }
            jar.putNextEntry(new JarEntry("META-INF/services/com.ash.suci.graph.spi.GraphProvider"));
            jar.write((provider + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }
}
