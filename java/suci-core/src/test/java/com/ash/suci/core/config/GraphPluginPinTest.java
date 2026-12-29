// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@code graph.plugin-sha256} (Sprint 12): read from suci.yaml and from flat properties, checked, and only beside a plugins folder. */
class GraphPluginPinTest {

    private static final String GOOD = """
            node: { id: suci-1, address: "https://suci-1:8443" }
            database: { url: "jdbc:postgresql://db:5432/suci", user: suci, password: x }
            lake: { root: "s3://bank-suci-lake/", format: iceberg }
            auth: { token-secret: "0123456789abcdef0123456789abcdef-token" }
            """;

    private static final String DIGEST = "ab".repeat(32);

    @Test
    void aPinIsReadAndNeedsAPluginsFolder() {
        SuciConfig c = SuciConfig.parse(GOOD + "graph: { provider: sparql, plugins-dir: /opt/suci/plugins, plugin-sha256: \"" + DIGEST.toUpperCase() + "\" }",
                k -> null);
        assertEquals(DIGEST, c.graph().pluginSha256(), "kept in lower case");
        assertNull(SuciConfig.parse(GOOD, k -> null).graph().pluginSha256());
        assertThrows(SuciConfigException.class, () -> SuciConfig.parse(GOOD + "graph: { provider: sparql, plugin-sha256: \"" + DIGEST + "\" }", k -> null));
        assertThrows(SuciConfigException.class, () -> SuciConfig.parse(GOOD + "graph: { provider: sparql, plugins-dir: /p, plugin-sha256: abc }", k -> null));
    }

    @Test
    void flatPropertiesCarryIt() {
        SuciConfig c = SuciConfig.fromProperties(Map.of("node.id", "suci-2", "node.address", "http://suci-2:19490", "database.url", "jdbc:postgresql://db/suci",
                "database.user", "suci", "lake.root", "/data/lake", "graph.plugins-dir", "/opt/p", "graph.plugin-sha256", DIGEST,
                "auth.token-secret", "0123456789abcdef0123456789abcdef-x"));
        assertEquals(DIGEST, c.graph().pluginSha256());
        SuciConfig blank = SuciConfig.fromProperties(Map.of("node.id", "suci-2", "node.address", "http://suci-2:19490", "database.url",
                "jdbc:postgresql://db/suci", "database.user", "suci", "lake.root", "/data/lake", "graph.plugin-sha256", "",
                "auth.token-secret", "0123456789abcdef0123456789abcdef-x"));
        assertNull(blank.graph().pluginSha256(), "a blank ${VAR:} is unset");
    }
}
