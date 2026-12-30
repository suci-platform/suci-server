// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import java.sql.Connection;
import java.time.Instant;
import java.util.UUID;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Leakage v10, the {@code timing} family on the diff's door (S16 §6 timing probe 1), through the real server (MockMvc, the whole filter chain,
 * the real database), judged by {@link V10Timing}: the order-balanced paired shift of the medians within max(0.5 ms, 2%), K-S beside it.
 * <ol>
 * <li>{@code t1}, {@code t1f}, {@code t1h}: a diff of a Volume the reader reads with one side withdrawn (@3), published but not yet effective
 * (@4) or held (@5), each against an Edition number that is not there (@9) on the same Volume, all the one 404 (leakage v10 review, ruling 2:
 * the secret is whether Edition N exists);</li>
 * <li>{@code t1v}: a diff of a Volume the reader may not read against a missing one (the diff review's "the same one read");</li>
 * <li>{@code t1m}, recorded only: the withdrawn side against a missing Volume, for the LIMITS line on the diff's reads;</li>
 * <li>the control {@code planted-2x}: the absent-Edition door against itself with twice the gate on one side, which the gate must find in the
 * same run (S16 ruling 6); unseen, the run is VOID.</li>
 * </ol>
 * Probes 2 to 5 are measured in two copied worlds ({@link LeakageV10WorldsTimingTest}).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(LeakageV10Recorder.class)
@V10(family = "timing", timing = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV10TimingTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv10-timing");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", VAULT = "ou=Vault,o=Bank";
    static final String STACK = "ou=Pol," + RISK, V = "cn=Limits," + STACK, NOPE = "cn=Nope," + STACK, BOX = "ou=Box," + VAULT, HV = "cn=Hidden," + BOX;
    static final String TITLE = "Market Risk Limits Policy", ABSENT = "9";

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv10t_", "leakv10-timing-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(VAULT), NodeType.WING, "Vault");
            dir.add(CallNumber.parse(STACK), NodeType.STACK, "Pol");
            dir.add(CallNumber.parse(BOX), NodeType.STACK, "Box");
            dir.add(CallNumber.parse(V), NodeType.VOLUME, "Limits");
            dir.add(CallNumber.parse(HV), NodeType.VOLUME, "Hidden");
            PgAccessControl ac = new PgAccessControl(ds);
            ac.addPrincipal("rita", PrincipalKind.USER, "rita");
            ac.assignRole("rita", "reader", CallNumber.parse(RISK), Instant.now().minusSeconds(3600), "setup");
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                V10Bank.signingKey(c, "leakv10-timing-1");
                V10Bank.edition(c, V, 1, TITLE, "The VaR limit is EUR 12m.", V10Bank.DESK, "12000000", true);
                V10Bank.edition(c, V, 2, TITLE, "The VaR limit is EUR 10m.", V10Bank.DESK, "10000000", true);
                UUID v3 = V10Bank.edition(c, V, 3, TITLE, "The VaR limit is EUR 9m.", V10Bank.DESK, "9000000", true);
                V10Bank.event(c, v3, "QUARANTINED");
                UUID v4 = V10Bank.card(c, V, 4, Instant.now().plus(java.time.Duration.ofDays(30)));       // published, not yet effective
                V10Bank.passages(c, v4, TITLE, "Not yet effective: EUR 7m.");
                V10Bank.fact(c, v4, 1, 0, V10Bank.DESK, V10Bank.VAR, "7000000", "EUR", "t1");
                V10Bank.event(c, v4, "PUBLISHED");
                UUID v5 = V10Bank.edition(c, V, 5, TITLE, "Held: EUR 6m.", V10Bank.DESK, "6000000", false);   // held by the SHACL gate
                V10Bank.hold(c, v5);
                V10Bank.edition(c, HV, 1, "Vault Memo", "The vault holds EUR 5m.", V10Bank.DESK, "5000000", true);
                V10Bank.edition(c, HV, 2, "Vault Memo", "The vault holds EUR 4m.", V10Bank.DESK, "4000000", true);
            }
        });
        registry.add("suci.search.embed.models-dir", () -> F.home.resolve("no-models").toString());
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    static MockHttpServletRequestBuilder bare(String volume, String from, String to) {
        return get("/api/v1/editions/diff").param("volume", volume).param("from", from).param("to", to);
    }

    static MockHttpServletRequestBuilder diff(String volume, String from, String to) {
        return bare(volume, from, to).header("Authorization", F.bearer("rita"));
    }

    /** One timed call of a fresh request; its status must be 404 (checked after the clock stops). */
    V7Timing.Call timed(String volume, String from, String to) {
        return () -> {
            MockHttpServletRequestBuilder r = diff(volume, from, to);
            long t = System.nanoTime();
            int status = mvc.perform(r).andReturn().getResponse().getStatus();
            long d = System.nanoTime() - t;
            if (status != 404) {
                throw new IllegalStateException("a timed call answered " + status + ", not 404");
            }
            return d;
        };
    }

    void sameRefusal(String volume, String from, String to) throws Exception {
        assertEquals(V8Fixture.shape(F.call(mvc, "rita", bare(volume, from, to), null), volume),
                V8Fixture.shape(F.call(mvc, "rita", bare(NOPE, from, to), null), NOPE), "the one 404 before it is timed");
    }

    /**
     * A hidden Edition of a Volume the reader reads against an Edition number that is not there, on the same Volume (review ruling 2): the
     * secret is whether Edition N exists, so that is the baseline. Both are the one 404 before anything is timed.
     */
    void hiddenAgainstAbsent(String what, String hidden) throws Exception {
        assertEquals(V8Fixture.shape(F.call(mvc, "rita", bare(V, "2", hidden), null), V),
                V8Fixture.shape(F.call(mvc, "rita", bare(V, "2", ABSENT), null), V), "the one 404 before it is timed");
        V10Timing.require("timing", V10Timing.judge(what, timed(V, "2", hidden), timed(V, "2", ABSENT)));
    }

    @Test
    @Order(1)
    @V10(key = "t1")
    void aDiffWithAWithdrawnSideAgainstAnEditionNumberThatIsNotThere() throws Exception {
        hiddenAgainstAbsent("t1 diff, a withdrawn side vs an Edition that is not there", "3");
    }

    @Test
    @Order(2)
    @V10(key = "t1f")
    void aDiffWithANotYetEffectiveSideAgainstAnEditionNumberThatIsNotThere() throws Exception {
        hiddenAgainstAbsent("t1f diff, a not yet effective side vs an Edition that is not there", "4");
    }

    @Test
    @Order(3)
    @V10(key = "t1h")
    void aDiffWithAHeldSideAgainstAnEditionNumberThatIsNotThere() throws Exception {
        hiddenAgainstAbsent("t1h diff, a held side vs an Edition that is not there", "5");
    }

    @Test
    @Order(4)
    @V10(key = "t1v")
    void aDiffOfAHiddenVolumeAgainstAMissingOne() throws Exception {
        sameRefusal(HV, "1", "2");
        V10Timing.require("timing", V10Timing.judge("t1v diff, hidden Volume vs a missing one", timed(HV, "1", "2"), timed(NOPE, "1", "2")));
    }

    /**
     * Recorded only (review ruling 2): a hidden side of a Volume the reader reads against a missing Volume. The reader already knows the Volume
     * is there, so this times nothing secret; the figure stands beside the LIMITS line on the diff's reads, and gates nothing.
     */
    @Test
    @Order(5)
    @V10(key = "t1m")
    void aHiddenSideAgainstAMissingVolumeIsRecorded() throws Exception {
        sameRefusal(V, "2", "3");
        V10Timing.Result r = V10Timing.judge("t1m diff, a withdrawn side vs a missing Volume (recorded)", timed(V, "2", "3"), timed(NOPE, "2", "3"));
        LeakageV10Recorder.measured("timing", "t1m hidden side vs a missing Volume", "recorded, not gated (leakage v10 review, ruling 2)",
                com.ash.suci.eval.leakage.LeakageV10.figures("probeVerdict", r.verdict().name(), "attempts", r.attempts().size()));
    }

    /** The control (S16 ruling 6): the t1 door against itself, one side slowed by twice the gate; the gate must find it. */
    @Test
    @Order(20)
    @V10(key = "planted-2x", control = true, twiceGate = true)
    void thePlantedShiftOfTwiceTheGateIsFound() throws Exception {
        V10Timing.requireTwiceGate("timing", V10Timing.judgeTwiceGate("planted 2x gate on the t1 door", timed(V, "2", ABSENT), timed(V, "2", ABSENT)));
    }
}
