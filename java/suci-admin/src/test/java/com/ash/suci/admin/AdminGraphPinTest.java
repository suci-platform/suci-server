// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ash.suci.graph.spi.GraphProviders;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code graph plugin-sha256} (Sprint 12 foundation): the digest an operator writes into graph.plugin-sha256, with no server and no database. */
class AdminGraphPinTest {

    @Test
    void printsThePluginsDigest(@TempDir Path dir) throws Exception {
        Path jar = Files.write(dir.resolve("store.jar"), new byte[] {1, 2, 3});
        SuciAdminTest.Run r = SuciAdminTest.run("graph", "plugin-sha256", jar.toString());
        assertEquals(0, r.code(), r.err());
        assertEquals(GraphProviders.pluginSha256(jar), r.out().strip());
        assertEquals(64, r.out().strip().length());
        assertEquals(2, SuciAdminTest.run("graph", "plugin-sha256").code(), "the plugin is needed");
    }
}
