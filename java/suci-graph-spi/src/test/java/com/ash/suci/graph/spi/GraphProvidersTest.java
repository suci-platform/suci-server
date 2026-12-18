// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A provider built at test time into a jar in a plugins folder is found, by name, in its own class loader. */
class GraphProvidersTest {

    private static final String SOURCE = """
            package demo;
            import com.ash.suci.graph.spi.*;
            import java.util.*;
            public final class DemoProvider implements GraphProvider {
                public String name() { return "demo-graph"; }
                public List<com.ash.suci.tools.settings.SettingSpec> settings() { return List.of(); }
                public GraphStore open(Map<String, String> options, javax.sql.DataSource catalog) { throw new UnsupportedOperationException(); }
            }
            """;

    @Test
    void findsAPluginInItsOwnClassLoader(@TempDir Path tmp) throws Exception {
        Path src = Files.createDirectories(tmp.resolve("src/demo")).resolve("DemoProvider.java");
        Files.writeString(src, SOURCE);
        Path classes = Files.createDirectories(tmp.resolve("classes"));
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-cp", System.getProperty("java.class.path"), "-d", classes.toString(), src.toString());
        assertEquals(0, rc, "the demo provider compiles");

        Path plugin = Files.createDirectories(tmp.resolve("plugins/demo"));
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(plugin.resolve("demo-graph.jar")))) {
            jar.putNextEntry(new JarEntry("demo/DemoProvider.class"));
            jar.write(Files.readAllBytes(classes.resolve("demo/DemoProvider.class")));
            jar.putNextEntry(new JarEntry("META-INF/services/com.ash.suci.graph.spi.GraphProvider"));
            jar.write("demo.DemoProvider\n".getBytes(StandardCharsets.UTF_8));
        }

        GraphProvider p = GraphProviders.named("demo-graph", tmp.resolve("plugins"));
        assertEquals("demo-graph", p.name());
        assertTrue(p.getClass().getClassLoader().getName().startsWith("graph-plugin:"));
        assertNotSame(GraphProvider.class.getClassLoader(), p.getClass().getClassLoader());
    }

    @Test
    void namesWhatIsAvailableWhenAProviderIsMissing(@TempDir Path tmp) {
        var e = assertThrows(GraphException.class, () -> GraphProviders.named("neo4j", tmp));
        assertEquals(GraphException.Kind.INVALID, e.kind());
        assertTrue(e.getMessage().contains("available"), e.getMessage());
        assertThrows(GraphException.class, () -> GraphProviders.named("x", tmp.resolve("missing")));
    }

    @Test
    void aFileThatIsNotAJarIsIgnored(@TempDir Path tmp) throws Exception {
        try (OutputStream o = Files.newOutputStream(tmp.resolve("notes.txt"))) {
            o.write(1);
        }
        assertEquals(List.of(), List.copyOf(GraphProviders.all(tmp).keySet()));
    }
}
