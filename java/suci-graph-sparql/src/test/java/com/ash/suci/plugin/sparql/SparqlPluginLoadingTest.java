// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.spi.GraphProviders;
import com.ash.suci.tools.settings.SettingSpec;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The plugin loads as a graph plugin: from its folder, pinned by its digest, in its own class loader whose parent shows only the graph SPI,
 * the settings package and the Call Number, and it works there (it opens a store and reaches the endpoint) with nothing else of the server.
 *
 * <p>The test's own class path holds the plugin's classes too, so the server side is played by a class loader of its own holding only the
 * graph SPI, suci-core and tools-settings, as the server's would see a plugin folder it does not otherwise know.
 */
class SparqlPluginLoadingTest {

    @Test
    void thePluginLoadsFromItsFolderInIsolationAndWorks(@TempDir Path tmp) throws Exception {
        Path plugins = Files.createDirectories(tmp.resolve("plugins"));
        Path folder = Files.createDirectories(plugins.resolve("sparql"));
        jar(Path.of(SparqlProvider.class.getProtectionDomain().getCodeSource().getLocation().toURI()), folder.resolve("suci-graph-sparql.jar"));
        String digest = GraphProviders.pluginSha256(folder);

        URL[] server = Stream.of(GraphProviders.class, CallNumber.class, SettingSpec.class)
                .map(c -> c.getProtectionDomain().getCodeSource().getLocation()).distinct().toArray(URL[]::new);
        try (URLClassLoader host = new URLClassLoader("server", server, ClassLoader.getPlatformClassLoader());
             MiniSparqlEndpoint e = new MiniSparqlEndpoint()) {
            Class<?> providers = host.loadClass(GraphProviders.class.getName());
            Object provider = providers.getMethod("named", String.class, Path.class, String.class).invoke(null, "sparql", plugins, digest);
            ClassLoader loader = provider.getClass().getClassLoader();
            assertEquals("graph-plugin:sparql", loader.getName());
            assertNotSame(SparqlProvider.class, provider.getClass(), "the folder's copy, not the test class path's");
            for (String hidden : List.of("org.apache.jena.query.Query", "org.junit.jupiter.api.Test", "com.ash.suci.query.SparqlParser")) {
                assertThrows(ClassNotFoundException.class, () -> loader.loadClass(hidden), hidden);
            }
            assertEquals(host.loadClass("com.ash.suci.graph.spi.GraphProvider"), loader.loadClass("com.ash.suci.graph.spi.GraphProvider"),
                    "the SPI is the server's");

            Class<?> spi = host.loadClass("com.ash.suci.graph.spi.GraphProvider");
            Object store = spi.getMethod("open", Map.class, javax.sql.DataSource.class).invoke(provider, PluginStores.options(e), null);
            Method healthy = host.loadClass("com.ash.suci.graph.spi.GraphStore").getMethod("healthy");
            assertTrue((Boolean) healthy.invoke(store), "it reaches the endpoint with the JDK alone");
            host.loadClass("com.ash.suci.graph.spi.GraphStore").getMethod("close").invoke(store);

            var refused = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> providers.getMethod("named", String.class, Path.class, String.class).invoke(null, "sparql", plugins, "0".repeat(64)));
            assertTrue(refused.getCause().getMessage().contains("matches graph.plugin-sha256"));
        }
    }

    /** The plugin's classes and service file as one jar, as the module's build assembles it into target/plugins/sparql/. */
    private static void jar(Path classes, Path jar) throws Exception {
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar)); Stream<Path> files = Files.walk(classes)) {
            for (Path f : files.filter(Files::isRegularFile).sorted().toList()) {
                out.putNextEntry(new JarEntry(classes.relativize(f).toString().replace('\\', '/')));
                out.write(Files.readAllBytes(f));
            }
        }
    }
}
