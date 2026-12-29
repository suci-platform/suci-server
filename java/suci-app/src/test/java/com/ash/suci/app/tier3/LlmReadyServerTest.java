// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.ash.suci.app.DropDatabaseAfterClose;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Comparator;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The language model in the node's readiness (S13 §0): {@code llm} is reported and never makes the node DOWN. With no provider it is
 * {@code off}; the bundled module, when it runs a model here, reports its own state through {@code LlmStatus}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestExecutionListeners(listeners = DropDatabaseAfterClose.class, mergeMode = TestExecutionListeners.MergeMode.MERGE_WITH_DEFAULTS)
class LlmReadyServerTest {

    static Path home;

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        String admin = System.getenv("SUCI_TEST_DB_URL");
        String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        String pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        String db = "suci_llmready_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + db);
        }
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + db + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        home = Files.createTempDirectory("suci-llmready-home");
        registry.add("suci.node.id", () -> "llmready-1");
        registry.add("suci.node.address", () -> "http://localhost:19497");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> "test-token-secret-0123456789abcdef-llmready");
        // off whatever SUCI_MODELS_DIR says: unset providers become bundled where the bundled model is (S13 §6)
        registry.add("suci.llm.providers", () -> "none");
    }

    @AfterAll
    static void removeHome() throws Exception {
        if (home != null && Files.exists(home)) {
            try (var all = Files.walk(home)) {
                for (Path f : all.sorted(Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    Files.deleteIfExists(f);
                }
            }
        }
    }

    @Test
    void withNoProviderTheModelIsReportedOff() throws Exception {
        JsonNode r = new ObjectMapper().readTree(mvc.perform(get("/api/v1/health/ready")).andReturn().getResponse().getContentAsString());
        assertEquals("off", r.path("llm").path("state").asText(), r.toString());
        assertEquals("ok", r.path("schema").asText(), "the node answers with the schema it was built for: " + r);
    }
}
