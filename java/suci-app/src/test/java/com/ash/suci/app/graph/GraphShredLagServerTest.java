// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.spi.GraphCapabilities;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.graph.spi.GraphWriter;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * A shred with the graph in an external store that lags (Sprint 12 gate): the shred commits its DropGraphs to the outbox, and it is
 * confirmed only when the <b>store's own</b> position reaches the last of them. The catalogue's {@code graph_positions} past the drop must
 * not count: until the store says it is there, the shred is pending, in {@link GraphShreds} and in the Edition's {@code verify}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class GraphShredLagServerTest {

    static final GraphFixture F = new GraphFixture("test-token-secret-0123456789abcdef-graphz");
    static final String BANK = "o=Lag Bank", VOL = "cn=Vol,ou=Stack,ou=Wing,o=Lag Bank";
    /** Where the store says it is: the test moves it. */
    static final AtomicLong STORE_AT = new AtomicLong();

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    GraphShreds shreds;
    @Autowired
    com.ash.suci.persistence.PgEditionKeys editionKeys;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        // the relay waits for the server-wide snapshot horizon: on the relay's own PostgreSQL when there is one
        F.database(registry, System.getenv().getOrDefault("SUCI_TEST_RELAY_DB_URL", System.getenv("SUCI_TEST_DB_URL")), "suci_graphz_", "graphz-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Lag Bank");
            dir.add(CallNumber.parse("ou=Wing," + BANK), NodeType.WING, "Wing");
            dir.add(CallNumber.parse("ou=Stack,ou=Wing," + BANK), NodeType.STACK, "Stack");
            dir.add(CallNumber.parse(VOL), NodeType.VOLUME, "Vol");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(3_600);
            ac.addPrincipal("walt", PrincipalKind.USER, "walt");
            ac.assignRole("walt", "writer", CallNumber.parse(BANK), before, "setup");
            ac.addPrincipal("rhea", PrincipalKind.USER, "rhea");
            ac.assignRole("rhea", "reader", CallNumber.parse(BANK), before, "setup");
            ac.addPrincipal("abe", PrincipalKind.USER, "abe");
            ac.assignRole("abe", "auditor", null, before, "setup");
        });
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    @TestConfiguration
    static class LaggingStore {
        @Bean(destroyMethod = "close")
        @Primary
        GraphStores laggingGraphStores(DataSource ds) {
            return new GraphStores(() -> null, new SuciConfig.Graph("lagging-test", null, Map.of()), ds, Lagging::new);
        }
    }

    @Test
    void aShredIsPendingUntilTheStoresOwnPositionReachesTheDrop() throws Exception {
        JsonNode e = F.publish(mvc, "walt", VOL, GraphFixture.text("Doc lag", "LAG-CANARY"), null, "DONE");
        String keyId = e.path("keyId").asText();
        assertTrue(shreds.of(keyId).isEmpty(), "not shredded: nothing to confirm");
        com.ash.suci.app.ShredApproval.destroy(editionKeys, ds, keyId, "key-custodian");
        GraphShreds.Confirmation c = shreds.of(keyId).orElseThrow();
        long drop = c.dropPosition();
        assertTrue(drop > 0, "the shred wrote its DropGraphs to the outbox: " + c);
        assertFalse(c.confirmed(), "the store is at " + STORE_AT.get() + ": " + c);
        // the catalogue's record says the drop was relayed (a relay records it after the store answers): that is not the store's word
        F.sqlRun("INSERT INTO suci.graph_positions (provider, position) VALUES ('lagging-test', " + drop + ") "
                + "ON CONFLICT (provider) DO UPDATE SET position = EXCLUDED.position");
        assertFalse(shreds.of(keyId).orElseThrow().confirmed(), "graph_positions is past the drop, the store is not");
        assertEquals("SHRED_PENDING", verify(e).path("graphStore").asText());
        STORE_AT.set(drop - 1);
        assertFalse(shreds.of(keyId).orElseThrow().confirmed(), "one short of the drop");
        STORE_AT.set(drop);
        assertTrue(shreds.of(keyId).orElseThrow().confirmed(), "at the drop");
        assertEquals("SHRED_CONFIRMED", verify(e).path("graphStore").asText());
    }

    JsonNode verify(JsonNode e) throws Exception {
        return F.read(mvc.perform(get("/api/v1/editions/" + e.path("cardId").asText() + "/verify").header("Authorization", F.bearer("abe")))
                .andExpect(status().isOk()));
    }

    /** Outside the catalogue's transaction; applies nothing; its position is {@link #STORE_AT}. */
    static final class Lagging implements GraphStore {
        private final GraphStore base = new GraphAsOfExternalServerTest.NoHistoryStore();

        @Override
        public String provider() {
            return "lagging-test";
        }

        @Override
        public GraphCapabilities capabilities() {
            return base.capabilities();
        }

        @Override
        public GraphReader reader() {
            return base.reader();
        }

        @Override
        public GraphWriter writer() {
            return (changes, upTo, token) -> new GraphPosition(STORE_AT.get());
        }

        @Override
        public GraphPosition position() {
            return new GraphPosition(STORE_AT.get());
        }

        @Override
        public void clear(String confirm) {
        }

        @Override
        public boolean healthy() {
            return true;
        }

        @Override
        public void close() {
        }
    }
}
