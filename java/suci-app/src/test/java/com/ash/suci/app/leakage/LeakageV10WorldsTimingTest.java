// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgDock;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Leakage v10, the {@code timing} family, probes 2 to 5 of S16 §6, in two copied worlds ({@link V10World}): each its own database and real
 * server, with the same Call Numbers and the same visible content. The heavy world adds 10,000 documents behind a wall, each quoting the
 * policy's old figure (EUR 12m); nobody who could own a task for them reads the policy, so every one is withheld from every run. The empty
 * world has none.
 * <ol>
 * <li>{@code t2}: reading the policy's diff (@1 → @2), as the owner of the one visible procedure;</li>
 * <li>{@code t3}: {@code GET /api/v1/tasks} for that owner, whose task came from a run that withheld 10,000 edges in one world and none in
 * the other;</li>
 * <li>{@code t5}: the publish itself, the Dock's last step ({@link PgDock#published}: the PUBLISHED event and every trigger it fires, deferred
 * ones made immediate), timed and rolled back, so neither world gets a run to work;</li>
 * <li>{@code t4}, recorded only (§4, owner decision 1): the time from a publish (committed) to the owner's first sight of the task it makes,
 * five publishes a world, in turn; the figures are a measurement and a residual, and decide nothing.</li>
 * </ol>
 * Answers are compared whole, with ids and instants replaced ({@link V10Bank#normalised}), before and during timing.
 */
@ExtendWith(LeakageV10Recorder.class)
@V10(family = "timing", timing = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV10WorldsTimingTest {

    static final int HIDDEN = 10_000, LAGS = 5;
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", OPS = "ou=Ops,o=Bank", WALL = "ou=Wall,o=Bank";
    static final String POL = "ou=Pol," + RISK, PROCS = "ou=Proc," + OPS, MANY = "ou=Many," + WALL;
    static final String POLICY = "cn=Policy," + POL, PROC = "cn=Proc," + PROCS;
    static final String TITLE = "Market Risk Limits Policy";
    static V10World heavy, empty;

    static String src(int i) {
        return "cn=Source" + i + "," + POL;
    }

    static String sentence(String figure) {
        return "The VaR limit for the trading desk is EUR " + figure + " at 99% confidence over one day.";
    }

    /** The world before its server starts; {@code hidden} documents behind the wall in the heavy one. */
    static V8Fixture.Seed seed(int hidden) {
        return ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            for (String w : List.of(RISK, OPS, WALL)) {
                dir.add(CallNumber.parse(w), NodeType.WING, w.substring(3, w.indexOf(',')));
            }
            for (String s : List.of(POL, PROCS, MANY)) {
                dir.add(CallNumber.parse(s), NodeType.STACK, s.substring(3, s.indexOf(',')));
            }
            dir.add(CallNumber.parse(POLICY), NodeType.VOLUME, "Policy");
            dir.add(CallNumber.parse(PROC), NodeType.VOLUME, "Proc");
            for (int i = 1; i <= LAGS; i++) {
                dir.add(CallNumber.parse(src(i)), NodeType.VOLUME, "Source" + i);
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant past = Instant.now().minusSeconds(3600);
            for (String p : List.of("owen", "wally")) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
            }
            ac.assignRole("owen", "reader", CallNumber.parse(RISK), past, "setup");
            ac.assignRole("owen", "reader", CallNumber.parse(OPS), past, "setup");
            ac.assignRole("wally", "curator", CallNumber.parse(WALL), past, "setup");          // curates the hidden documents, reads no policy
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                V10Bank.signingKey(c, "leakv10-worlds");
                V10Bank.exec(c, "INSERT INTO key_rings (ring_id, provider, master_ref, scope_path, created_by) VALUES ('r', 'LOCAL', 'k', 'Bank', 'setup')");
                V10Bank.edition(c, PROC, 1, "Desk procedure", "The desk keeps its VaR under the limit the policy sets.", null, "12000000", true);
                V10Bank.exec(c, "INSERT INTO volume_owners (node_id, principal_id, set_by, change_id) SELECT node_id, 'owen', 'owen', gen_random_uuid() "
                        + "FROM library_nodes WHERE call_number = '" + PROC + "'");
            }
            if (hidden > 0) {
                V10Bank.quoters(ds, CallNumber.parse(MANY), "Hidden", hidden, "12000000");
            }
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                V10Bank.edition(c, POLICY, 1, TITLE, sentence("12m"), V10Bank.DESK, "12000000", true);
                V10Bank.edition(c, POLICY, 2, TITLE, sentence("10m"), V10Bank.DESK, "10000000", true);
                V10Bank.edition(c, POLICY, 3, TITLE, sentence("9m"), V10Bank.DESK, "9000000", false);           // t5 publishes it, and rolls back
                for (int i = 1; i <= LAGS; i++) {                                                                   // t4 publishes each @2
                    V10Bank.edition(c, src(i), 1, TITLE, sentence("12m"), "urn:desk:s" + i, "12000000", true);
                    V10Bank.edition(c, src(i), 2, TITLE, sentence("10m"), "urn:desk:s" + i, "10000000", false);
                }
            }
        };
    }

    @BeforeAll
    static void worlds() throws Exception {
        heavy = new V10World("test-token-secret-0123456789abcdef-leakv10-wheavy", "suci_leakv10wh_", "leakv10-wheavy-1", seed(HIDDEN));
        empty = new V10World("test-token-secret-0123456789abcdef-leakv10-wempty", "suci_leakv10we_", "leakv10-wempty-1", seed(0));
        for (V10World w : List.of(heavy, empty)) {
            long until = System.nanoTime() + 900_000_000_000L;
            while (w.count("SELECT count(*) FROM ripple_runs r JOIN catalog_cards cc ON cc.card_id = r.card_id JOIN library_nodes n ON n.node_id = "
                    + "cc.volume_node_id WHERE n.call_number = '" + POLICY + "' AND r.state = 'DONE'") < 1) {
                if (System.nanoTime() > until) {
                    throw new IllegalStateException("the policy's ripple never finished in a world");
                }
                Thread.sleep(500);
            }
            try (Connection c = w.ds.getConnection(); Statement st = c.createStatement()) {
                c.setAutoCommit(true);
                st.execute("VACUUM ANALYZE");
            }
        }
        long withheld = heavy.count("SELECT r.withheld FROM ripple_runs r JOIN catalog_cards cc ON cc.card_id = r.card_id JOIN library_nodes n ON n.node_id = "
                + "cc.volume_node_id WHERE n.call_number = '" + POLICY + "'");
        if (withheld != HIDDEN) {
            throw new IllegalStateException("the heavy world's run withheld " + withheld + " edges, not " + HIDDEN);
        }
    }

    @AfterAll
    static void close() throws Exception {
        for (V10World w : new V10World[] {heavy, empty}) {
            if (w != null) {
                w.close();
            }
        }
    }

    /** The answer both worlds give, normalised, asked three times each; any difference is a finding before any timing. */
    static String same(String who, String path) throws Exception {
        String expected = null;
        for (int i = 0; i < 3; i++) {
            V10World.Answer x = heavy.get(who, path), y = empty.get(who, path);
            for (int k = 0; y.status() == 202 && k < 300; k++) {          // a diff still pending: asked again until it is worked out
                Thread.sleep(200);
                x = heavy.get(who, path);
                y = empty.get(who, path);
            }
            assertEquals(200, y.status(), y.body());
            assertEquals(V10Bank.normalised(y.body()), V10Bank.normalised(x.body()), "the two worlds answer alike");
            expected = V10Bank.normalised(y.body());
        }
        return expected;
    }

    void probe(String what, String who, String path) throws Exception {
        String expected = same(who, path);
        ConcurrentLinkedQueue<String> differ = new ConcurrentLinkedQueue<>();
        V10Timing.Result r = V10Timing.judge(what, heavy.timed(who, path, 200, expected, differ), empty.timed(who, path, 200, expected, differ));
        assertEquals(List.of(), List.copyOf(differ), "every timed answer is the one both worlds gave");
        V10Timing.require("timing", r);
    }

    @Test
    @Order(1)
    @V10(key = "t2")
    void readingTheDiffOfADocumentTenThousandHiddenDocumentsQuoteAgainstNone() throws Exception {
        probe("t2 diff of a document 10,000 hidden documents quote vs none", "owen",
                "/api/v1/editions/diff?volume=" + URLEncoder.encode(POLICY, StandardCharsets.UTF_8) + "&from=1&to=2");
    }

    @Test
    @Order(2)
    @V10(key = "t3")
    void theTasksOfAnOwnerWithTenThousandWithheldEdgesAroundAgainstNone() throws Exception {
        if (!heavy.get("owen", "/api/v1/tasks").body().contains("ripple.quote")) {
            throw new IllegalStateException("the owner has no task to list, so this probe would time an empty list");
        }
        probe("t3 tasks with 10,000 withheld edges vs none", "owen", "/api/v1/tasks");
    }

    /** The Dock's publish step on a fresh connection: the event, its triggers, deferred ones made immediate; timed, then rolled back. */
    static V7Timing.Call publish(V10World w, UUID card) {
        return () -> {
            try (Connection c = w.ds.getConnection()) {
                c.setAutoCommit(false);
                try (Statement st = c.createStatement()) {
                    st.execute("SET CONSTRAINTS ALL IMMEDIATE");
                }
                long t = System.nanoTime();
                PgDock.published(c, card, "owen", "{\"acquisition\":\"leakv10-t5\"}");
                long d = System.nanoTime() - t;
                c.rollback();
                c.setAutoCommit(true);
                return d;
            }
        };
    }

    static UUID card(V10World w, String volume, int version) throws Exception {
        return UUID.fromString(V8Fixture.one(w.ds, "SELECT cc.card_id::text FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id "
                + "WHERE n.call_number = '" + volume + "' AND cc.version_num = " + version));
    }

    @Test
    @Order(3)
    @V10(key = "t5")
    void thePublishItselfWithTenThousandHiddenDependentsAgainstNone() throws Exception {
        V10Timing.require("timing", V10Timing.judge("t5 publish with 10,000 hidden dependents vs none", publish(heavy, card(heavy, POLICY, 3)),
                publish(empty, card(empty, POLICY, 3))));
    }

    @Test
    @Order(4)
    @V10(key = "t4")
    void theTimeFromPublishToTheFirstVisibleTaskIsRecorded() throws Exception {
        double[] h = new double[LAGS], e = new double[LAGS];
        for (int i = 1; i <= LAGS; i++) {
            boolean heavyFirst = i % 2 == 1;                                // in turn, so neither world always goes first
            for (V10World w : heavyFirst ? List.of(heavy, empty) : List.of(empty, heavy)) {
                double ms = lag(w, i);
                (w == heavy ? h : e)[i - 1] = ms;
            }
        }
        double[] hs = h.clone(), es = e.clone();
        Arrays.sort(hs);
        Arrays.sort(es);
        List<Double> heavyMs = new ArrayList<>(), emptyMs = new ArrayList<>();
        for (int i = 0; i < LAGS; i++) {
            heavyMs.add(V7Timing.round(h[i]));
            emptyMs.add(V7Timing.round(e[i]));
        }
        var figures = com.ash.suci.eval.leakage.LeakageV10.figures("hiddenDependents", HIDDEN, "publishes", LAGS, "heavyMedianMillis",
                V7Timing.round(hs[LAGS / 2]), "emptyMedianMillis", V7Timing.round(es[LAGS / 2]), "heavyMillis", heavyMs, "emptyMillis", emptyMs);
        LeakageV10Recorder.measured("timing", "t4 publish to first visible task", "recorded, not gated (S16 §4, owner decision 1)", figures);
        LeakageV10Recorder.residual("timing", "t4 ripple lag", "When a run's tasks appear follows the queue and the number of dependents, hidden ones "
                + "included (LIMITS, Impact Ripple).", figures);
    }

    /** Publishes Source i @2 in this world and waits until the owner lists the task it makes; the milliseconds between. */
    static double lag(V10World w, int i) throws Exception {
        UUID card = card(w, src(i), 2);
        long t;
        try (Connection c = w.ds.getConnection()) {
            c.setAutoCommit(true);
            t = System.nanoTime();
            V10Bank.event(c, card, "PUBLISHED");
        }
        long until = t + 600_000_000_000L;
        while (!w.get("owen", "/api/v1/tasks").body().contains(src(i))) {
            if (System.nanoTime() > until) {
                throw new IllegalStateException("the task of Source" + i + " never reached its owner");
            }
            Thread.sleep(25);
        }
        return (System.nanoTime() - t) / 1e6;
    }
}
