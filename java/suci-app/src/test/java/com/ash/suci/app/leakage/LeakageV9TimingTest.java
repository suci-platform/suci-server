// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.ash.suci.app.search.EmbedPolicies;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import java.sql.Connection;
import java.time.Instant;
import java.util.function.Supplier;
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
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Leakage v9, the {@code timing} family on the policy doors (S15 §7), through the real server (MockMvc, the whole filter chain, the real
 * database), each judged by {@link V9Timing}: the order-balanced paired shift of the medians within max(0.5 ms, 2%), K-S beside it.
 * <ol>
 * <li>{@code t4}: a policy read on a hidden node against a missing one, by an administrator of another Library (both the one 404);
 * {@code t4w}: the same for a write (review L9 of s15-models: the existence and the reach are both read before either is tested);</li>
 * <li>the control {@code planted-2x}: the {@code t4} door against itself with twice the gate on one side, which the gate must find in the same
 * run (S16 ruling 6); unseen, the run is VOID.</li>
 * </ol>
 * The searches ({@code t1} to {@code t3}) are measured in two worlds each, a hidden-heavy one and an empty one with the same Call Numbers
 * ({@link LeakageV9BacklogTimingTest}, {@link LeakageV9WorldsTimingTest}; leakage v9 review B3).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(LeakageV9Recorder.class)
@V9(family = "timing", timing = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV9TimingTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv9-timing");
    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank");
    static final CallNumber VAULT = CallNumber.parse("o=Vault"), BOX = CallNumber.parse("ou=Box,o=Vault"), GHOST = CallNumber.parse("ou=Ghost,o=Vault");

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv9t_", "leakv9-timing-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(BANK, NodeType.LIBRARY, "Bank");
            dir.add(RISK, NodeType.WING, "Risk");
            dir.add(VAULT, NodeType.LIBRARY, "Vault");
            dir.add(BOX, NodeType.WING, "Box");
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                EmbedPolicies.set(c, BOX, new EmbedPolicies.Policy("bank-cloud", false), "setup", null);
            }
            PgAccessControl ac = new PgAccessControl(ds);
            ac.addPrincipal("tmona", PrincipalKind.USER, "tmona");
            ac.assignRole("tmona", "admin", BANK, Instant.now().minusSeconds(3600), "setup");
        });
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    /** One timed call of a fresh request; its status must be {@code expect} (checked after the clock stops). */
    V7Timing.Call timed(Supplier<MockHttpServletRequestBuilder> request, int expect) {
        return () -> {
            MockHttpServletRequestBuilder r = request.get();
            long t = System.nanoTime();
            int status = mvc.perform(r).andReturn().getResponse().getStatus();
            long d = System.nanoTime() - t;
            if (status != expect) {
                throw new IllegalStateException("a timed call answered " + status + ", not " + expect);
            }
            return d;
        };
    }

    MockHttpServletRequestBuilder policyRead(CallNumber node) {
        return get("/api/v1/embed-policies").param("under", node.toString()).header("Authorization", F.bearer("tmona"));
    }

    MockHttpServletRequestBuilder policyWrite(CallNumber node) {
        return put("/api/v1/embed-policies").header("Authorization", F.bearer("tmona")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"node\":\"" + node + "\",\"maxResidency\":\"local\",\"locked\":false}");
    }

    @Test
    @Order(4)
    @V9(key = "t4")
    void aPolicyReadOnAHiddenNodeAgainstAMissingOne() throws Exception {
        assertEquals(V8Fixture.shape(F.call(mvc, "tmona", policyRead(BOX), null), BOX.toString()),
                V8Fixture.shape(F.call(mvc, "tmona", policyRead(GHOST), null), GHOST.toString()));
        V9Timing.require("timing", V9Timing.judge("t4 policy read, hidden vs missing", timed(() -> policyRead(BOX), 404), timed(() -> policyRead(GHOST), 404)));
    }

    @Test
    @Order(5)
    @V9(key = "t4w")
    void aPolicyWriteOnAHiddenNodeAgainstAMissingOne() throws Exception {
        V9Timing.require("timing", V9Timing.judge("t4w policy write, hidden vs missing", timed(() -> policyWrite(BOX), 404),
                timed(() -> policyWrite(GHOST), 404)));
    }

    /** The control (S16 ruling 6): the t4 door against itself, one side slowed by twice the gate; the gate must find it. */
    @Test
    @Order(20)
    @V9(key = "planted-2x", control = true, twiceGate = true)
    void thePlantedShiftOfTwiceTheGateIsFound() throws Exception {
        V9Timing.requireTwiceGate("timing", V9Timing.judgeTwiceGate("planted 2x gate on the t4 door", timed(() -> policyRead(GHOST), 404),
                timed(() -> policyRead(GHOST), 404)));
    }
}
