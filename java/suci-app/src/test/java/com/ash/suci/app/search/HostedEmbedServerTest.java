// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.app.search.FakeEmbeddingsServer.Step;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.embed.hosted.Canary;
import com.ash.suci.embed.hosted.HostedIdentity;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.PgVectors;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * A hosted model in use, end to end (S15 §1, §2), against {@link FakeEmbeddingsServer} on the loopback address declared {@code bank-cloud}: a
 * plain Edition under a policy that says {@code local} is not sent; a sealed Edition is not sent even under a wide policy; an embed job failed
 * part-way and held by a provider's Retry-After resumes where it stopped, stores the provider's vectors (scaled, rounded, the model's size) and
 * sends each passage to be answered once; one {@code embed.hosted.send} line per run, with counts and hashes; the key in no log, audit line, job
 * detail or status.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
@ExtendWith(OutputCaptureExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HostedEmbedServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-hosted15";
    static final String KEY = "sk-hosted-server-key-5e0a77";
    static final String BANK = "o=Bank", STACK = "ou=Desk,ou=Risk,o=Bank";
    static final String RUN = HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
    static final int DIMS = 128;
    static final String MODEL = "fake-embed-128";
    static final String IDENTITY = "{\"kind\":\"hosted\",\"protocol\":\"openai-embeddings/1\",\"family\":\"fake\",\"model\":\"fake-embed\",\"revision\":\"1\","
            + "\"dimensions\":128,\"maxInputChars\":4000}";
    static String admin, name, url, user, pw;
    static Path testHome;
    static FakeEmbeddingsServer fake;

    /** A policy the test widens and narrows: rule 1 (sealed content local only) is EmbedPolicy's own and cannot be overridden. */
    static final class Switchable extends EmbedPolicy {
        volatile String furthest = "local";

        Switchable(DataSource ds) {
            super(ds);
        }

        @Override
        protected String furthest(PgEditions.Card edition) {
            return furthest;
        }
    }

    @TestConfiguration
    static class Policies {
        @Bean
        @Primary
        Switchable testEmbedPolicy(DataSource ds) {
            return new Switchable(ds);
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    Switchable policy;
    @Autowired
    EmbedderRegistry embedders;
    @Autowired
    EmbedStatus embedStatus;
    @Autowired
    DataSource ds;
    final ObjectMapper json = new ObjectMapper();

    static String volume(String v) {
        return "cn=" + v + "," + STACK;
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_hosted_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        HostedIdentity identity = HostedIdentity.parse(IDENTITY);
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse("ou=Risk,o=Bank"), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(STACK), NodeType.STACK, "Desk");
            for (String v : List.of("Narrow", "Resume", "Sealed", "Key")) {
                dir.add(CallNumber.parse(volume(v)), NodeType.VOLUME, v);
            }
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                st.execute("INSERT INTO encryption_policies (node_id, mode, set_by) SELECT node_id, 'NONE', 'setup' FROM library_nodes WHERE call_number IN ('"
                        + volume("Narrow") + "', '" + volume("Resume") + "', '" + volume("Key") + "')");
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO embed_models (model_id, kind, sha256, identity, canary, dimensions, licence, added_by) "
                        + "VALUES (?, 'hosted', ?, ?::jsonb, ?::jsonb, ?, 'test', 'test')")) {
                    ps.setString(1, MODEL);
                    ps.setString(2, identity.sha256());
                    ps.setString(3, IDENTITY);
                    ps.setString(4, Canary.json(FakeEmbeddingsServer.canary(DIMS)));
                    ps.setInt(5, DIMS);
                    ps.executeUpdate();
                }
                st.execute("SELECT embed_model_index('" + MODEL + "')");
                st.execute("UPDATE embed_model_in_use SET model_id = '" + MODEL + "'");
            }
            PgAccessControl ac = new PgAccessControl(ds);
            ac.addPrincipal("wes", PrincipalKind.USER, "wes");
            ac.assignRole("wes", "writer", CallNumber.parse(BANK), Instant.now().minusSeconds(60), "setup");
        }
        fake = new FakeEmbeddingsServer(DIMS);
        registry.add("suci.node.id", () -> "hosted-1");
        registry.add("suci.node.address", () -> "http://localhost:19495");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        Path home = Files.createTempDirectory("suci-hosted-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.dock.poll-millis", () -> "200");
        registry.add("suci.dock.max-attempts", () -> "8");
        registry.add("suci.search.embed.mode", () -> "off");                     // no file model on this node: only the hosted one
        registry.add("suci.search.embed.hosted.base-url", () -> fake.baseUrl());
        registry.add("suci.search.embed.hosted.residency", () -> "bank-cloud");
        registry.add("suci.search.embed.hosted.api-key", () -> KEY);
        registry.add("suci.search.embed.batch", () -> "1");
        registry.add("suci.search.embed.attempts", () -> "1");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            } catch (Exception ignored) {
                // a throwaway database on a test server
            }
        }));
    }

    @AfterAll
    static void cleanUp() throws Exception {
        if (fake != null) {
            fake.close();
        }
        if (testHome != null && Files.exists(testHome)) {
            try (var all = Files.walk(testHome)) {
                for (var f : all.sorted(Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    Files.deleteIfExists(f);
                }
            }
        }
    }

    static String bearer(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(3600), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    static String doc(String canary) {
        return "---\ntitle: Limits " + canary + "\n---\n# Limits\n\nThe CET1 ratio must be at least 4.5% for " + canary + ".\n\n## Exposures\n\n"
                + "Large exposures must not exceed a quarter of eligible capital.\n\n## Desks\n\n| Desk | Limit (EUR m) | Owner |\n|---|---:|---|\n| Rates | 120 | "
                + canary + " |\n| FX | 80 | Ann |\n";
    }

    /** Uploads a Markdown Edition, waits for its acquisition to be DONE, and returns its card id. */
    String publish(String volume, String text, boolean encrypt) throws Exception {
        JsonNode up = json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", volume).param("encrypt", String.valueOf(encrypt))
                .header("Authorization", bearer("wes")).contentType(MediaType.parseMediaType("text/markdown")).content(text.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String id = up.get("acquisition").get("acquisitionId").asText();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            JsonNode a = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + id).header("Authorization", bearer("wes"))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            if (!"RUNNING".equals(a.get("state").asText())) {
                assertEquals("DONE", a.get("state").asText(), a.toString());
                return up.get("cardId").asText();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("acquisition " + id + " did not finish");
    }

    List<String> sql(String query) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(query)) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        }
    }

    int count(String query) throws Exception {
        return Integer.parseInt(sql(query).getFirst());
    }

    int passages(String card) throws Exception {
        return count("SELECT count(*) FROM suci.catalog_chunks WHERE card_id = '" + card + "'");
    }

    int stored(String card) throws Exception {
        return count("SELECT count(*) FROM suci.chunk_vectors JOIN suci.catalog_chunks USING (chunk_id) WHERE card_id = '" + card + "' AND model_id = '"
                + MODEL + "'");
    }

    /** Every text the fake answered with vectors, the canary's sentences left out. */
    List<String> answeredPassages() {
        return fake.embedded().stream().filter(t -> !Canary.SENTENCES.contains(t)).toList();
    }

    /** The hosted model has passed its canary, then the fake forgets what it was asked. */
    void checked() {
        embedders.check(new PgVectors.Model(MODEL, HostedIdentity.parse(IDENTITY).sha256(), DIMS, PgVectors.Model.HOSTED, IDENTITY));
        fake.clear();
    }

    void quiet(String card, String canary) throws Exception {
        Thread.sleep(1_500);                                          // long enough for a queued job to have been taken
        for (FakeEmbeddingsServer.Request r : fake.requests()) {
            assertFalse(r.body().contains(canary), "never sent: " + r.body());
        }
        assertEquals(0, stored(card));
        assertEquals(0, count("SELECT count(*) FROM suci.work_queue WHERE kind = 'embed' AND payload->>'card' = '" + card + "'"), "not even queued");
    }

    @Test
    @Order(1)
    void aPlainEditionIsNotSentWhilePolicySaysLocal() throws Exception {
        policy.furthest = "local";
        checked();
        String canary = "NARROW" + RUN;
        long before = (long) embedStatus.administrators().get("keptInside");
        String card = publish(volume("Narrow"), doc(canary), false);
        quiet(card, canary);
        assertTrue((long) embedStatus.administrators().get("keptInside") > before, "counted in status, for administrators");
        assertFalse(embedStatus.report().containsKey("keptInside"), "never in the health answer anyone may read");
    }

    @Test
    @Order(2)
    void aSealedEditionIsNeverSentWhateverThePolicySays() throws Exception {
        policy.furthest = "external";
        try {
            checked();
            String canary = "SEALED" + RUN;
            String card = publish(volume("Sealed"), doc(canary), true);
            quiet(card, canary);
        } finally {
            policy.furthest = "local";
        }
    }

    @Test
    @Order(3)
    void aJobFailedPartWayAndHeldByTheProviderResumesWhereItStoppedAndSendsEachPassageOnce() throws Exception {
        policy.furthest = "bank-cloud";
        try {
            checked();
            fake.then(Step.ok(), Step.status(500), Step.ok(), Step.busy(429, "1"));
            String canary = "RESUME" + RUN;
            // one section more than doc() gives (three passages), so the job can fail part-way and resume
            String card = publish(volume("Resume"), doc(canary) + "\n## Liquidity\n\nThe LCR must stay above 100% for " + canary + ".\n", false);
            int n = passages(card);
            assertTrue(n >= 4, "enough passages to fail part-way: " + n);
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            while (System.nanoTime() < until && !"DONE".equals(sql("SELECT coalesce(max(state), '') FROM suci.work_queue WHERE kind = 'embed' AND payload->>'card' = '"
                    + card + "'").getFirst())) {
                Thread.sleep(100);
            }
            assertEquals(n, stored(card), "every passage has its vector after the run that failed and the run that was held");
            List<String> answered = answeredPassages();
            assertEquals(n, answered.size(), "each passage answered once, never twice: " + answered);
            assertEquals(n, new HashSet<>(answered).size());
            assertEquals(2, fake.requests().stream().filter(r -> r.status() != 200).count(), "the 500 and the 429");
            for (FakeEmbeddingsServer.Request r : fake.requests()) {
                assertFalse(r.all().contains(card), "no card id is sent");
                assertFalse(r.all().contains(STACK) || r.all().contains("wes"), "no path and no principal is sent");
                assertFalse(r.body().contains("\"user\""), "never the user field");
            }
            // the stored vectors are the provider's, scaled to length one and rounded to 16-bit floats, of the model's size
            Set<String> left = new HashSet<>(answered);
            for (String v : sql("SELECT embedding::text FROM suci.chunk_vectors JOIN suci.catalog_chunks USING (chunk_id) WHERE card_id = '" + card + "'")) {
                float[] got = parse(v);
                assertEquals(DIMS, got.length);
                String match = left.stream().filter(t -> close(FakeEmbeddingsServer.kept(t, DIMS), got)).findFirst().orElse(null);
                assertTrue(match != null, "a stored vector is the provider's for one of the texts sent");
                left.remove(match);
            }
            List<String> sends = sql("SELECT outcome || ' ' || target FROM suci.audit_log WHERE action = 'embed.hosted.send' AND target LIKE '%card=" + card
                    + "%' ORDER BY audit_id");
            assertTrue(sends.stream().filter(s -> s.startsWith("FAILED ")).count() >= 2, sends.toString());
            assertTrue(sends.getLast().startsWith("ALLOWED ") && sends.getLast().contains("model=" + MODEL) && sends.getLast().contains("residency=bank-cloud")
                    && sends.getLast().contains("host=127.0.0.1"), sends.toString());
            for (String s : sends) {
                assertFalse(s.contains(canary) || s.contains("CET1"), "counts and hashes, never text: " + s);
            }
            JsonNode detail = json.readTree(sql("SELECT payload->'detail' FROM suci.work_queue WHERE kind = 'embed' AND payload->>'card' = '" + card + "'")
                    .getFirst());
            assertEquals("hosted", detail.get("path").asText());
            assertEquals("bank-cloud", detail.get("residency").asText());
        } finally {
            policy.furthest = "local";
        }
    }

    @Test
    @Order(4)
    void theKeyIsInNoLogNoAuditLineNoJobDetailAndNoStatus(CapturedOutput output) throws Exception {
        policy.furthest = "bank-cloud";
        try {
            checked();
            fake.then(Step.status(401));
            String card = publish(volume("Key"), doc("KEY" + RUN), false);
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < until && fake.requests().isEmpty()) {
                Thread.sleep(100);
            }
            Thread.sleep(500);
            assertEquals(1, fake.requests().size(), "the refused key is not tried again in a loop");
            assertEquals(List.of("Bearer " + KEY), fake.requests().getFirst().headers().get("Authorization"), "the key goes in its header");
            assertTrue(count("SELECT count(*) FROM suci.audit_log WHERE action = 'embed.hosted.send' AND outcome = 'FAILED' AND target LIKE '%key=refused%'") >= 1);
            List<String> places = new ArrayList<>(sql("SELECT action || ' ' || target || ' ' || outcome FROM suci.audit_log"));
            places.addAll(sql("SELECT payload::text || ' ' || coalesce(error, '') FROM suci.work_queue"));
            places.addAll(sql("SELECT key || '=' || value FROM suci.config_overrides"));
            places.add(embedStatus.administrators().toString());
            places.add(mvc.perform(get("/api/v1/health/ready")).andReturn().getResponse().getContentAsString());
            places.add(output.getAll());
            for (String p : places) {
                assertFalse(p.contains(KEY), "the key is not in: " + p.substring(0, Math.min(200, p.length())));
            }
            assertTrue(card.length() > 0);
        } finally {
            policy.furthest = "local";
        }
    }

    static float[] parse(String halfvec) {
        String[] parts = halfvec.substring(1, halfvec.length() - 1).split(",");
        float[] out = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = Float.parseFloat(parts[i].strip());
        }
        return out;
    }

    static boolean close(float[] a, float[] b) {
        if (a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            if (Math.abs(a[i] - b[i]) > 1e-3) {
                return false;
            }
        }
        return true;
    }
}
