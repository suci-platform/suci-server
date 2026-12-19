// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.dock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The Dock's extension points, end to end (Sprint 10). A {@link DockStep} bean replaces the saga's {@code facts} stub and runs in its
 * place; a {@link DockJob} bean adds a work kind that publish queues, inside the publish transaction, for the Editions it wants, and the workers
 * run it after publication. A step the saga does not name, or one built into the Dock, cannot be registered.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class DockStepServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-dockstep";
    static final String STACK = "ou=Credit,ou=Risk,o=Bank";
    static final String JOB = "test-after-publish";
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;
    static final AtomicInteger FACTS_RUNS = new AtomicInteger();
    static final List<UUID> JOB_CARDS = java.util.Collections.synchronizedList(new ArrayList<>());

    @TestConfiguration
    static class Extensions {
        @Bean
        DockStep factsStep() {
            return new DockStep() {
                @Override
                public String name() {
                    return "facts";
                }

                @Override
                public boolean run(Context ctx) {
                    FACTS_RUNS.incrementAndGet();
                    int bytes = ctx.open().content().length;
                    return ctx.finish("{\"bytes\":" + bytes + ",\"by\":\"test\"}", c -> {
                    });
                }
            };
        }

        @Bean
        DockJob afterPublish() {
            return new DockJob() {
                @Override
                public String kind() {
                    return JOB;
                }

                @Override
                public boolean wanted(PgEditions.Card card) {
                    return card.volume().toString().startsWith("cn=Wanted");
                }

                @Override
                public void run(Context ctx) {
                    JOB_CARDS.add(ctx.card().cardId());
                    ctx.done(c -> {
                    });
                }
            };
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    DockService dock;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_ds_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse("ou=Risk,o=Bank"), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(STACK), NodeType.STACK, "Credit");
            dir.add(CallNumber.parse("cn=Wanted," + STACK), NodeType.VOLUME, "Wanted");
            dir.add(CallNumber.parse("cn=Plain," + STACK), NodeType.VOLUME, "Plain");
            PgAccessControl ac = new PgAccessControl(ds);
            ac.addPrincipal("wes", PrincipalKind.USER, "wes");
            ac.assignRole("wes", "writer", CallNumber.parse("ou=Risk,o=Bank"), Instant.now().minusSeconds(60), "setup");
        }
        registry.add("suci.node.id", () -> "dockstep-1");
        registry.add("suci.node.address", () -> "http://localhost:19499");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-ds-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.dock.poll-millis", () -> "200");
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
        if (testHome != null && java.nio.file.Files.exists(testHome)) {
            try (var all = java.nio.file.Files.walk(testHome)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    java.nio.file.Files.deleteIfExists(f);
                }
            }
        }
    }

    static String bearer(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    JsonNode upload(String volume) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", volume).header("Authorization", bearer("wes"))
                .contentType(MediaType.parseMediaType("text/markdown")).content("# Limits\n\nEUR 5m per name.\n".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    JsonNode await(String id) throws Exception {
        for (int i = 0; i < 400; i++) {
            JsonNode a = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + id).header("Authorization", bearer("wes"))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            if (!"RUNNING".equals(a.get("state").asText())) {
                return a;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("acquisition " + id + " did not finish");
    }

    static JsonNode step(JsonNode a, String name) {
        for (JsonNode s : a.get("steps")) {
            if (s.get("step").asText().equals(name)) {
                return s;
            }
        }
        throw new AssertionError("no step " + name);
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

    @Test
    void aStepBeanRunsInItsPlaceInTheSagaAndAJobBeanRunsAfterPublishForTheEditionsItWants() throws Exception {
        assertTrue(dock.kinds().containsAll(List.of(DockJob.EXTRACT3, DockJob.LAKE_TABLES, JOB)), dock.kinds().toString());
        int before = FACTS_RUNS.get();
        JsonNode wanted = upload("cn=Wanted," + STACK);
        JsonNode plain = upload("cn=Plain," + STACK);
        JsonNode a = await(wanted.get("acquisition").get("acquisitionId").asText());
        JsonNode b = await(plain.get("acquisition").get("acquisitionId").asText());
        assertEquals("DONE", a.get("state").asText(), a.toString());
        assertEquals("DONE", b.get("state").asText(), b.toString());
        JsonNode facts = step(a, "facts");
        assertEquals("DONE", facts.get("state").asText(), facts.toString());
        assertEquals("test", facts.get("detail").get("by").asText());
        assertTrue(facts.get("detail").get("bytes").asInt() > 0);
        assertEquals(before + 2, FACTS_RUNS.get(), "once per Edition");

        String card = wanted.get("cardId").asText();
        assertEquals("[\"" + JOB + "\"]", step(a, "publish").get("detail").get("jobs").toString(), "decided in the publishing transaction");
        assertTrue(step(b, "publish").get("detail").path("jobs").isMissingNode(), "nothing wanted, nothing queued");
        for (int i = 0; i < 200 && !JOB_CARDS.contains(UUID.fromString(card)); i++) {
            Thread.sleep(100);
        }
        assertEquals(List.of(UUID.fromString(card)), JOB_CARDS, "the wanted Edition only, once");
        assertEquals(List.of("DONE|" + card), sql("SELECT state || '|' || (payload->>'card') FROM suci.work_queue WHERE kind = '" + JOB + "'"));
        assertEquals(List.of(), sql("SELECT kind FROM suci.work_queue WHERE kind IN ('" + DockJob.EXTRACT3 + "', '" + DockJob.LAKE_TABLES + "')"),
                "the stubs want nothing");
    }

    @Test
    void onlyAStepTheSagaNamesAndDoesNotBuildInCanBeProvided() {
        DockStep graph = new DockStep() {
            @Override
            public String name() {
                return "graph";
            }

            @Override
            public boolean run(Context ctx) {
                return false;
            }
        };
        assertThrows(IllegalArgumentException.class, () -> dock.register(List.of(graph), List.of()));
    }
}
