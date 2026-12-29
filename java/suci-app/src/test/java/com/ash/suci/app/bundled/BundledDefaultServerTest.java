// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.bundled;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.ash.suci.app.DropDatabaseAfterClose;
import com.ash.suci.embed.ModelPieces;
import com.ash.suci.llm.Gateway;
import com.ash.suci.llm.LlmSettings;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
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
 * The bundled model as the default (S13 §6): with {@code suci.llm.providers} not set and the model folder and a runtime folder for this platform
 * in {@code suci.models.dir}, the gateway's one provider is {@code bundled}, local, known by the pinned digest, and {@code /health/ready} reports
 * it {@code idle} (started on the first call, never at boot by default). Without them the default stays off; a set value is never changed.
 */
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestExecutionListeners(listeners = DropDatabaseAfterClose.class, mergeMode = TestExecutionListeners.MergeMode.MERGE_WITH_DEFAULTS)
class BundledDefaultServerTest {

    static final String MODEL = "tiny-bundled-model";
    static Path home, models;
    static String sha;

    @Autowired
    MockMvc mvc;

    @Autowired
    Gateway gateway;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        String admin = System.getenv("SUCI_TEST_DB_URL");
        String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        String pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        String db = "suci_bundled_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + db);
        }
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + db + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        home = Files.createTempDirectory("suci-bundled-home");
        models = home.resolve("models");
        sha = tinyModel(home, models);
        registry.add("suci.node.id", () -> "bundled-1");
        registry.add("suci.node.address", () -> "http://localhost:19498");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> "test-token-secret-0123456789abcdef-bundled");
        registry.add("suci.search.embed.mode", () -> "off");
        registry.add("suci.models.dir", models::toString);
        registry.add("suci.llm.provider.bundled.model", () -> MODEL);
    }

    /** A 2,000-byte stand-in for the GGUF in two pieces, and an empty runtime folder for this platform: what the default looks for. */
    static String tinyModel(Path root, Path models) throws Exception {
        Path src = Files.createDirectories(root.resolve("src"));
        byte[] b = new byte[2_000];
        new java.util.Random(3).nextBytes(b);
        Files.write(src.resolve("model.gguf"), b);
        String s = ModelPieces.sha256(src.resolve("model.gguf"));
        ModelPieces.cut(src, models.resolve(MODEL), "model.gguf", s, new ModelPieces.Source(MODEL, "r1", "test", "MIT"), 1_000);
        String os = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).startsWith("windows") ? "win" : "linux";
        String arch = System.getProperty("os.arch").matches("aarch64|arm64") ? "aarch64" : "x64";
        Files.createDirectories(models.resolve("runtime/llama-server-v1.2.0").resolve(os + "-" + arch));
        return s;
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
    void withTheModelAndARuntimeTheDefaultProviderIsTheBundledModelIdleUntilItsFirstCall() throws Exception {
        assertEquals(1, gateway.routes().size());
        var info = gateway.routes().getFirst().info();
        assertEquals("bundled", info.kind());
        assertEquals("local", info.residency().wire());
        assertEquals(sha, info.modelDigest());
        assertEquals(1, gateway.routes().getFirst().config().concurrency(), "one request at a time");

        JsonNode r = new ObjectMapper().readTree(mvc.perform(get("/api/v1/health/ready")).andReturn().getResponse().getContentAsString());
        JsonNode llm = r.path("llm");
        assertEquals("idle", llm.path("state").asText(), r.toString());
        assertEquals(MODEL, llm.path("model").asText());
        assertEquals(sha, llm.path("modelSha256").asText());
        assertEquals("ok", r.path("schema").asText(), "reported, never DOWN: " + r);
        assertTrue(!Files.exists(home.resolve("cache/models")), "nothing is joined before the first call");
    }

    @Test
    void theDefaultIsOffWithoutTheModelAndASetValueIsNeverChanged() {
        org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(BundledDefaultServerTest.class);
        Map<String, String> p = new HashMap<>();
        p.put("suci.models.dir", home.resolve("no-models").toString());
        p.put("suci.home", home.toString());
        assertEquals("", BundledLlmConfiguration.providers(p::get, "n", log));
        p.put("suci.models.dir", models.toString());
        assertEquals("", BundledLlmConfiguration.providers(p::get, "n", log), "the default model folder (phi-4-mini-instruct-q4km) is not there");
        p.put("suci.llm.provider.bundled.model", MODEL);
        assertEquals("bundled", BundledLlmConfiguration.providers(p::get, "n", log));
        p.put("suci.llm.providers", "none");
        assertEquals("none", BundledLlmConfiguration.providers(p::get, "n", log));
        assertTrue(LlmSettings.from(k -> k.equals("suci.llm.providers") ? "none" : null).providers().isEmpty(), "none turns the gateway off");
        p.put("suci.llm.providers", "local-vllm");
        assertEquals("local-vllm", BundledLlmConfiguration.providers(p::get, "n", log));
    }
}
