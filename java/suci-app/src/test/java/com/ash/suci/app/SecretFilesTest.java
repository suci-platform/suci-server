// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.ash.suci.app.settings.OverrideRows;
import com.ash.suci.app.settings.SecretFiles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SecretFilesTest {

    @Test
    void aSecretsFileTwinWinsAndIsDropped(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("db-password");
        Files.writeString(f, "from-the-mounted-secret\nignored second line\n");
        Map<String, String> out = SecretFiles.resolve(Map.of("database.password", "in-the-file", "database.password-file", f.toString(),
                "auth.token-secret-file", "", "lake.root-file", "/not/a/secret"));
        assertEquals("from-the-mounted-secret", out.get("database.password"));
        assertFalse(out.containsKey("database.password-file"));
        assertFalse(out.containsKey("lake.root"), "only secrets have file twins");
    }

    @Test
    void whatARowMayNeverSet() {
        assertNull(OverrideRows.refusal("suci.cluster.heartbeat-seconds"));
        assertNull(OverrideRows.refusal("console.auth.recheck_seconds"));
        for (String k : new String[] {"suci.database.url", "suci.node.id", "suci.auth.enabled", "suci.identity.seed-admin", "suci.profile",
                "console.auth.token_secret", "suci.graph.options.password", "spring.main.banner-mode", "Suci.Lake.Root"}) {
            assertNotNull(OverrideRows.refusal(k), k);
        }
    }
}
