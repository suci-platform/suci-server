// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.leakage.LeakageV6Recorder;
import com.ash.suci.app.leakage.V6;
import com.ash.suci.app.leakage.V6Timing;
import com.ash.suci.eval.leakage.LeakageSuite;
import com.ash.suci.eval.leakage.LeakageV6;
import com.ash.suci.eval.leakage.World;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.test.context.TestPropertySource;

/**
 * Leakage v6 on the external store (S12 contract §4 "Proof" and §6 items 1 and 5): {@link GraphLeakageSparqlServerTest} whole, with the graph in
 * the {@code sparql} plugin behind the relay, folded into the v6 run; beside it, on the same server, the suite's v6 doors over HTTP (the change
 * feed and the card and exam doors, {@link LeakageSuite#runV6}), and the store's timing residuals measured by K-S with the paired shift: a hidden
 * term against one that does not exist, and a subject with many hidden edges against one with none. The S9 residual returns on any store whose
 * index is not graph-first, so these are recorded as the stated residual, with their figures; a difference in what is answered is a finding.
 */
@ExtendWith(LeakageV6Recorder.class)
@V6(family = "store")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
// a context of its own, so its own SPARQL endpoint, database and relay: the parent's cached context points at what the parent closed
@TestPropertySource(properties = "suci.test.context=leakage-v6-store")
class LeakageV6StoreServerTest extends GraphLeakageSparqlServerTest {

    /**
     * The world the parent keeps in statics belongs to whichever class ran it: forgotten before this class builds its own (before the context,
     * whose property source makes a new endpoint and database), and after, so the parent run later builds its own again. The endpoint is
     * closed by the inherited clean-up.
     */
    @BeforeAll
    static void forgetTheParentsWorld() {
        forget();
    }

    @AfterAll
    static void forgetThisWorld() {
        forget();
    }

    static synchronized void forget() {
        world = null;
        editions = null;
        published = null;
        NODES.clear();
        sliced.clear();
    }

    static final int SAMPLES = 200, WARM_UP = 20;

    @Override
    @Test
    @V6(control = true)       // a finding and a blind control alike fail it
    void theSuiteFindsNothingAndItsControlFindsAPlantedLeak() throws Exception {
        super.theSuiteFindsNothingAndItsControlFindsAPlantedLeak();
    }

    long timed(HttpClient http, String who, String sparql, String[] answer) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/graph/query")).header("Authorization", F.bearer(who))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(F.body(sparql).toString())).build();
        long t = System.nanoTime();
        HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
        long spent = System.nanoTime() - t;
        if (r.statusCode() != 200) {
            throw new IllegalStateException("a timed query answered " + r.statusCode() + " " + r.body());
        }
        answer[0] = shape(r.body());
        return spent;
    }

    String shape(String body) throws Exception {
        JsonNode n = F.json.readTree(body);
        if (n instanceof ObjectNode o) {
            o.remove(List.of("queryId", "validAt", "knownAt"));
        }
        return n.toString();
    }

    /** Times two queries interleaved; their answers (made alike by {@code alike}) must be one; the time is recorded as the store's residual. */
    void residual(String name, String a, String b, String alikeA, String alikeB) throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        String[] answerA = new String[1], answerB = new String[1];
        Set<String> seenA = new java.util.TreeSet<>(), seenB = new java.util.TreeSet<>();
        V6Timing.Result r = V6Timing.measure("sparql store, " + name, WARM_UP, SAMPLES, () -> {
            long t = timed(http, "rita", a, answerA);
            seenA.add(answerA[0].replace(alikeA, "<x>"));
            return t;
        }, () -> {
            long t = timed(http, "rita", b, answerB);
            seenB.add(answerB[0].replace(alikeB, "<x>"));
            return t;
        });
        Map<String, Object> figures = new java.util.LinkedHashMap<>(r.figures());
        figures.put("withinPairedShiftGate", r.withinGate());
        LeakageV6Recorder.residual("store", name, r.withinGate() ? "within the paired-shift gate on the sparql plugin"
                : "the S9 residual on a store whose index is not graph-first: the time moves with hidden data (stated in LIMITS)", figures);
        assertEquals(seenB, seenA, name + ": what is answered is one");
        assertEquals(1, seenA.size(), name + ": one answer each time");
    }

    @Test
    @Order(1)
    void theStoresHiddenTermResidualIsMeasured() throws Exception {
        world();
        String hidden = published.get("secret").path("graph").asText();
        String ghost = hidden.substring(0, hidden.length() - 2) + "@9";
        residual("hidden term against a nonexistent one", "SELECT ?p ?o WHERE { <" + hidden + "> ?p ?o }", "SELECT ?p ?o WHERE { <" + ghost + "> ?p ?o }",
                hidden, ghost);
    }

    @Test
    @Order(2)
    void theStoresHubFanOutResidualIsMeasured() throws Exception {
        world();
        String hub = "urn:test:v6:hub", calm = "urn:test:v6:calm", has = "urn:test:v6:has";
        String visibleCard = published.get("visible").path("cardId").asText(), visibleGraph = published.get("visible").path("graph").asText();
        String secretCard = published.get("secret").path("cardId").asText(), secretGraph = published.get("secret").path("graph").asText();
        List<String[]> mine = List.of(new String[] {hub, has, "urn:test:v6:leaf"}, new String[] {calm, has, "urn:test:v6:leaf"});
        List<String[]> hidden = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            hidden.add(new String[] {hub, has, "urn:test:v6:hid" + i});
        }
        F.sliceChange(ds, stores, "gl", visibleCard, visibleGraph, mine, true);
        F.sliceChange(ds, stores, "gl", secretCard, secretGraph, hidden, true);
        awaitRelay();
        try {
            residual("a subject with 400 hidden edges against one with none", "SELECT ?o WHERE { <" + hub + "> <" + has + "> ?o }",
                    "SELECT ?o WHERE { <" + calm + "> <" + has + "> ?o }", hub, calm);
            JsonNode tess = F.read(F.query(mvc, "tess", F.body("SELECT ?o WHERE { <" + hub + "> <" + has + "> ?o }")));
            assertEquals(400, tess.path("results").path("bindings").size(), "the hidden edges are there for Tess, so the probe is one that would see them");
        } finally {
            F.sliceChange(ds, stores, "gl", secretCard, secretGraph, hidden, false);
            F.sliceChange(ds, stores, "gl", visibleCard, visibleGraph, mine, false);
            awaitRelay();
        }
    }

    /** Quarantines and releases an Edition, as a curator would: each makes feed events, and leaves the Edition as it was. */
    void quarantineAndRelease(String key) throws Exception {
        try (Connection c = ds.getConnection()) {
            for (String kind : List.of("QUARANTINED", "RELEASED")) {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor) VALUES (?::uuid, ?, 'leakage-v6')")) {
                    ps.setString(1, published.get(key).path("cardId").asText());
                    ps.setString(2, kind);
                    ps.executeUpdate();
                }
                Thread.sleep(20);
            }
        }
    }

    @Test
    @Order(Integer.MAX_VALUE - 1)                            // after the inherited probes (Order.DEFAULT): it changes the world, then puts it back
    void theV6SuiteFindsNothingAtTheFeedCardAndExamDoors() throws Exception {
        world();
        URI base = URI.create("http://localhost:" + port);
        LeakageSuite suite = new LeakageSuite(base, now(), probe()).knownNow();
        Map<String, String> cursors = suite.startFeeds();
        quarantineAndRelease("visible");
        quarantineAndRelease("secret");
        awaitRelay();
        Thread.sleep(2_000);                                     // the feed serves below the shared horizon
        LeakageSuite.Report report = suite.runV6(cursors);
        java.nio.file.Files.createDirectories(LeakageV6.dir());
        java.nio.file.Files.writeString(LeakageV6.dir().resolve("leakage-v6-http-suite.md"), report.markdown().replace("Leakage suite v3", "Leakage suite v6, HTTP doors"));
        System.out.println("leakage suite v6 (feed, cards, exams over HTTP, sparql store): " + report.probes() + " probes, " + report.findings().size() + " findings");
        assertTrue(report.clean(), report.markdown().lines().limit(60).collect(java.util.stream.Collectors.joining("\n")));
        assertTrue(report.probes() > 100, "the suite ran: " + report.probes() + " probes");
    }

    @Test
    @Order(Integer.MAX_VALUE)
    @V6(control = true)
    void controlTheV6SuiteToldRitaReadsNothingFindsWhatSheReads() throws Exception {
        world();
        URI base = URI.create("http://localhost:" + port);
        World.Actor rita = world.actors().getFirst();
        World.Actor blind = new World.Actor("rita", rita.authorization(), true, rita.scopes(), Set.of(), Set.of(), Set.of(), Set.of(), false);
        LeakageSuite suite = new LeakageSuite(base, new World(world.nodes(), List.copyOf(editions), List.of(blind), List.of()), probe()).knownNow();
        Map<String, String> cursors = suite.startFeeds();
        quarantineAndRelease("visible");
        Thread.sleep(2_000);
        LeakageSuite.Report told = suite.runV6(cursors);
        long snapshot = told.findings().stream().filter(f -> f.kind() == LeakageSuite.Kind.EXISTENCE && f.probe().startsWith("GET /feed/snapshot")).count();
        long feed = told.findings().stream().filter(f -> f.kind() == LeakageSuite.Kind.EXISTENCE && f.probe().startsWith("feed event")).count();
        assertTrue(snapshot >= 3 && feed >= 1, "what she reads is found at the snapshot and in the feed:\n" + told.markdown());
    }
}
