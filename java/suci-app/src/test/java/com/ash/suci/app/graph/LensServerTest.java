// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.lens.GraphLens;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.LensRouter;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The Graph Lens in the server (Sprint 10, §4), turned on: it is wired behind the explorer, {@code /health} reports its state only (its
 * counters are for administrators), a two-hop
 * neighbourhood is answered through it, and a hidden anchor cannot be told from a missing one by time (K-S, 600 a side, pooled; fails at
 * p ≤ 0.01 with D ≥ 0.1). Both get their 404 before the Lens is asked, which is what makes them the same.
 */
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)   // its pool, listener and Lens are closed after it, not cached beside the others
class LensServerTest {

    static final GraphFixture F = new GraphFixture("test-token-secret-0123456789abcdef-lensq");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", TREASURY = "ou=Treasury,o=Bank";

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    GraphStores stores;
    @Autowired
    LensRouter router;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_lens_", "lens-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(TREASURY), NodeType.WING, "Treasury");
            PgAccessControl ac = new PgAccessControl(ds);
            ac.addPrincipal("priya", PrincipalKind.USER, "priya");
            ac.assignRole("priya", "reader", CallNumber.parse(RISK), Instant.now().minusSeconds(60), "setup");
            ac.addPrincipal("root", PrincipalKind.USER, "root");
            ac.assignRole("root", "admin", CallNumber.parse(BANK), Instant.now().minusSeconds(60), "setup");
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                for (String[] kg : List.of(new String[] {"risk", RISK}, new String[] {"tre", TREASURY})) {
                    st.execute("INSERT INTO domain_kgs (slug, iri, display_name, node_id, created_by) SELECT '" + kg[0] + "', 'urn:kg:" + kg[0] + "', '"
                            + kg[0] + "', node_id, 'setup' FROM library_nodes WHERE call_number = '" + kg[1] + "'");
                }
            }
        });
        registry.add("suci.graph.lens.enabled", () -> "true");
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    private static boolean written;

    /** Two reference graphs: a chain a → b → c in Risk, which Priya reads, and a secret pair in Treasury, which she does not. */
    synchronized GraphLens world() throws Exception {
        GraphLens lens = (GraphLens) router;
        if (!written) {
            List<GraphChange> ch = new ArrayList<>();
            ch.add(new GraphChange.CreateGraph("lens-risk", new Term.Iri("urn:kg:risk/ref"), GraphTier.DOMAIN, List.of(
                    q("urn:kg:risk/ref", "urn:x:a", "urn:x:b"), q("urn:kg:risk/ref", "urn:x:b", "urn:x:c"))));
            ch.add(new GraphChange.CreateGraph("lens-tre", new Term.Iri("urn:kg:tre/ref"), GraphTier.DOMAIN, List.of(
                    q("urn:kg:tre/ref", "urn:x:secret", "urn:x:s2"), q("urn:kg:tre/ref", "urn:x:s2", "urn:x:s3"))));
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                stores.writer().apply(c, ch);
                c.commit();
            }
            written = true;
        }
        long until = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < until) {
            long head;
            try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COALESCE(max(position), 0) FROM graph_outbox")) {
                rs.next();
                head = rs.getLong(1);
            }
            if (lens.current() && lens.applied() >= head) {
                return lens;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("the Lens did not catch up: " + lens.health());
    }

    static Quad q(String g, String s, String o) {
        return new Quad(new Term.Iri(g), new Term.Iri(s), new Term.Iri("urn:x:next"), new Term.Iri(o));
    }

    @Test
    void healthReportsTheLens() throws Exception {
        world();
        JsonNode ready = F.json.readTree(mvc.perform(get("/api/v1/health/ready")).andReturn().getResponse().getContentAsString());
        assertTrue(ready.path("graphLens").path("enabled").asBoolean(), ready.toString());
        assertEquals("READY", ready.path("graphLens").path("state").asText(), ready.toString());
        // the open check says only whether the Lens answers: nothing that moves with the data
        Set<String> keys = new HashSet<>();
        ready.path("graphLens").fieldNames().forEachRemaining(keys::add);
        assertEquals(Set.of("enabled", "state", "maxMemoryMb"), keys, ready.toString());
    }

    @Test
    void theLensCountersAreForAdministratorsOnly() throws Exception {
        world();
        JsonNode d = F.json.readTree(mvc.perform(get("/api/v1/admin/graph-lens").header("Authorization", F.bearer("root"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertTrue(d.has("edges") && d.has("answered") && d.has("outboxApplied"), d.toString());
        mvc.perform(get("/api/v1/admin/graph-lens").header("Authorization", F.bearer("priya"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/admin/graph-lens")).andExpect(status().isUnauthorized());
    }

    @Test
    void aTwoHopNeighbourhoodIsAnsweredThroughTheLens() throws Exception {
        world();
        long before = LensReads.ANSWERED.get();
        JsonNode n = F.json.readTree(mvc.perform(neighbourhood("urn:x:a")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        Set<String> nodes = new HashSet<>();
        n.path("nodes").forEach(x -> nodes.add(x.path("iri").asText()));
        assertEquals(Set.of("urn:x:a", "urn:x:b", "urn:x:c"), nodes, n.toString());
        assertEquals(before + 1, LensReads.ANSWERED.get(), "the Lens answered and the confirm step passed it");
        // the secret's neighbourhood is a 404 for her, as a node that does not exist
        mvc.perform(neighbourhood("urn:x:secret")).andExpect(status().isNotFound());
    }

    @Test
    void aHiddenAnchorCannotBeToldFromAMissingOneByTime() throws Exception {
        world();
        int timed = GraphLeakageServerTest.TIMED, warm = GraphLeakageServerTest.WARM_UP;
        double[] h = new double[timed], g = new double[timed];
        for (int i = -warm; i < timed; i++) {
            boolean hiddenFirst = (i & 1) == 0;
            long a = time(hiddenFirst ? "urn:x:secret" : "urn:x:nowhere");
            long b = time(hiddenFirst ? "urn:x:nowhere" : "urn:x:secret");
            if (i >= 0) {
                h[i] = hiddenFirst ? a : b;
                g[i] = hiddenFirst ? b : a;
            }
        }
        double d = GraphLeakageServerTest.ksD(h, g), p = GraphLeakageServerTest.ksPValue(h, g);
        double[] hs = h.clone(), gs = g.clone();
        Arrays.sort(hs);
        Arrays.sort(gs);
        String summary = "K-S hidden vs missing anchor, Lens on: n = " + timed + " a side, D = " + d + ", p = " + p + ", medians " + hs[timed / 2] / 1e3
                + " µs and " + gs[timed / 2] / 1e3 + " µs";
        System.out.println(summary);
        assertTrue(p > 0.01 || d < GraphLeakageServerTest.MAX_D, "the two can be told apart by time: " + summary);
    }

    private long time(String iri) throws Exception {
        long t = System.nanoTime();
        int code = mvc.perform(neighbourhood(iri)).andReturn().getResponse().getStatus();
        long d = System.nanoTime() - t;
        assertEquals(404, code);
        return d;
    }

    private MockHttpServletRequestBuilder neighbourhood(String iri) {
        return get("/api/v1/graph/neighbourhood").param("iri", iri).param("hops", "2").header("Authorization", F.bearer("priya"));
    }
}
