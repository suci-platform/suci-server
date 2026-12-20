// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class SuciConfigTest {

    private static final String GOOD = """
            node: { id: suci-1, address: "https://suci-1:8443" }
            database:
              url: jdbc:postgresql://db:5432/suci
              user: suci
              password: ${SUCI_DB_PASSWORD}
              pool-size: 20
            lake: { root: "s3://bank-suci-lake/", format: iceberg }
            cluster: { heartbeat-seconds: 5, lease-seconds: 15 }
            auth: { token-secret: "${SUCI_TOKEN_SECRET}", session-hours: 8 }
            """;

    private static final Map<String, String> ENV = Map.of("SUCI_DB_PASSWORD", "s3cret", "SUCI_TOKEN_SECRET", "0123456789abcdef0123456789abcdef-token");

    @Test
    void readsEverySection() {
        SuciConfig c = SuciConfig.parse(GOOD, ENV::get);
        assertEquals("suci-1", c.node().id());
        assertEquals("s3cret", c.database().password());
        assertEquals(20, c.database().poolSize());
        assertEquals("iceberg", c.lake().format());
        assertEquals(15, c.cluster().leaseSeconds());
        assertTrue(c.auth().enabled());
        assertEquals(8, c.auth().sessionHours());
    }

    @Test
    void signInIsOnByDefaultAndThenNeedsALongSecret() {
        var e = assertThrows(SuciConfigException.class, () -> SuciConfig.parse(GOOD.replace("  auth: { token-secret: \"${SUCI_TOKEN_SECRET}\", session-hours: 8 }\n", "")
                .replace("auth: { token-secret: \"${SUCI_TOKEN_SECRET}\", session-hours: 8 }\n", ""), ENV::get));
        assertTrue(e.getMessage().contains("auth.token-secret"), e.getMessage());
        assertFalse(SuciConfig.parse(GOOD, ENV::get).toString().contains("-token"), "the token secret is never shown");
    }

    @Test
    void defaults() {
        SuciConfig c = SuciConfig.parse("""
                node: { id: n1, address: "https://n1:8443" }
                database: { url: "jdbc:postgresql://db/suci", user: suci }
                lake: { root: /data/lake }
                auth: { enabled: false }
                """, Map.<String, String>of()::get);
        assertEquals(10, c.database().poolSize());
        assertEquals("delta", c.lake().format());
        assertEquals(5, c.cluster().heartbeatSeconds());
    }

    @Test
    void neverShowsThePassword() {
        String shown = SuciConfig.parse(GOOD, ENV::get).toString();
        assertFalse(shown.contains("s3cret"), shown);
        assertTrue(shown.contains("••••"));
    }

    @Test
    void refusesUnknownKeys() {
        var e = assertThrows(SuciConfigException.class, () -> SuciConfig.parse(GOOD.replace("pool-size", "poolsize"), ENV::get));
        assertTrue(e.getMessage().contains("database.poolsize"), e.getMessage());
    }

    @Test
    void refusesAMissingSecret() {
        var e = assertThrows(SuciConfigException.class, () -> SuciConfig.parse(GOOD, Map.<String, String>of()::get));
        assertTrue(e.getMessage().startsWith("database.password"), e.getMessage());
    }

    @Test
    void refusesBadValues() {
        assertThrows(SuciConfigException.class, () -> SuciConfig.parse(GOOD.replace("suci-1,", "Suci_1,"), ENV::get));
        assertThrows(SuciConfigException.class, () -> SuciConfig.parse(GOOD.replace("format: iceberg", "format: parquet"), ENV::get));
        assertThrows(SuciConfigException.class, () -> SuciConfig.parse(GOOD.replace("lease-seconds: 15", "lease-seconds: 10"), ENV::get));
        assertThrows(SuciConfigException.class, () -> SuciConfig.parse(GOOD.replace("jdbc:postgresql:", "jdbc:mysql:"), ENV::get));
        assertThrows(SuciConfigException.class, () -> SuciConfig.parse("node: [", ENV::get));
        assertThrows(SuciConfigException.class, () -> SuciConfig.parse("- a list", ENV::get));
    }

    @Test
    void theGraphIsInPostgresUnlessConfigured() {
        assertEquals("postgres", SuciConfig.parse(GOOD, ENV::get).graph().provider());
        SuciConfig c = SuciConfig.parse(GOOD + """
                graph:
                  provider: neptune
                  plugins-dir: /opt/suci/plugins
                  options: { endpoint: "https://g:8182", region: "${AWS_REGION:eu-central-1}" }
                """, ENV::get);
        assertEquals("neptune", c.graph().provider());
        assertEquals("/opt/suci/plugins", c.graph().pluginsDir());
        assertThrows(SuciConfigException.class, () -> SuciConfig.parse(GOOD + "graph: { provider: neo4j, plugins-dir: plugins }", ENV::get));
        assertEquals("eu-central-1", c.graph().options().get("region"));
        assertFalse(c.graph().toString().contains("https://g"), c.graph().toString());
        assertThrows(SuciConfigException.class, () -> SuciConfig.parse(GOOD + "graph: { provider: Neptune }", ENV::get));
        assertThrows(SuciConfigException.class, () -> SuciConfig.parse(GOOD + "graph: { store: neptune }", ENV::get));
    }

    @Test
    void anAerospikeLakeIsRefusedInOneSentence() {
        for (String lake : new String[] {"lake: { root: \"s3://bank-suci-lake/\", format: aerospike }", "lake: { root: \"aerospike://as:3000/suci\" }"}) {
            var e = assertThrows(SuciConfigException.class, () -> SuciConfig.parse(GOOD.replace("lake: { root: \"s3://bank-suci-lake/\", format: iceberg }", lake), ENV::get));
            assertEquals("Sūci Server does not support aerospike lakes (the Aerospike client is left out of its build for licence reasons): "
                    + "use a delta or iceberg lake.", e.getMessage(), lake);
        }
    }

    @Test
    void theSchemaIsSuciAndNotConfigurable() {
        assertEquals("suci", SuciConfig.SCHEMA);
    }

    @Test
    void bindsFlatPropertiesAsSpringGivesThem() {
        SuciConfig c = SuciConfig.fromProperties(Map.of("node.id", "suci-2", "node.address", "http://suci-2:19490",
                "database.url", "jdbc:postgresql://db/suci", "database.user", "suci", "database.password", "",
                "lake.root", "/data/lake", "graph.options.endpoint", "bolt://g:7687", "graph.plugins-dir", "",
                "auth.token-secret", "0123456789abcdef0123456789abcdef-x", "settings.file", "/etc/suci/base.ini"));
        assertEquals("suci-2", c.node().id());
        assertEquals("", c.database().password(), "a blank ${VAR:} is unset");
        assertEquals("bolt://g:7687", c.graph().options().get("endpoint"));
        assertEquals(null, c.graph().pluginsDir());
        assertTrue(c.auth().enabled());
    }

    @Test
    void aTypoInAPropertyIsRefused() {
        var e = assertThrows(SuciConfigException.class, () -> SuciConfig.fromProperties(Map.of("node.id", "n", "database.url", "jdbc:postgresql://d/s",
                "database.user", "u", "lake.root", "/l", "database.poolsize", "4", "auth.enabled", "false")));
        assertTrue(e.getMessage().contains("database.poolsize"), e.getMessage());
    }

    @Test
    void providerSignInKeysAreNotThisRecordsButTyposStillFail() {
        java.util.Map<String, String> flat = new java.util.HashMap<>(java.util.Map.of("node.id", "n1", "node.address", "http://n1:19490", "database.url", "jdbc:postgresql://h/d", "database.user", "u",
                "lake.root", "/l", "auth.token-secret", "0123456789abcdef0123456789abcdef-x",
                "auth.oidc.issuer", "https://login.microsoftonline.com/t/v2.0", "auth.oidc.enabled", "true"));
        org.junit.jupiter.api.Assertions.assertTrue(SuciConfig.fromProperties(flat).auth().enabled());
        flat.put("auth.sesion-hours", "3");
        var e = org.junit.jupiter.api.Assertions.assertThrows(SuciConfigException.class, () -> SuciConfig.fromProperties(flat));
        assertTrue(e.getMessage().contains("auth.sesion-hours"), e.getMessage());
    }
}
