// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.app.editions.EditionService;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.eval.leakage.LeakageSuite;
import com.ash.suci.eval.leakage.World;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgPeople;
import com.ash.suci.query.SparqlParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Leakage suite v3 with the graph in an external store (Sprint 12 gate): {@code graph.provider=sparql}, the plugin on the test class path,
 * a SPARQL store on loopback, every change carried there by the outbox relay (on the relay's own PostgreSQL). The same Library and actors
 * as {@link GraphLeakageServerTest}: 0 findings, and the control still finds a leak planted in the data. Beside it: a store that ignores
 * the query's dataset is caught by the plugin's probe and refuses every read, and a shred is confirmed only once the store has the drop.
 * The suite asks as known now ({@link LeakageSuite#knownNow()}): the store keeps no history, and an earlier {@code knownAt} over Domain KG
 * graphs is refused alike for every reader (GraphAsOfExternalServerTest).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class GraphLeakageSparqlServerTest {

    static final GraphFixture F = new GraphFixture("test-token-secret-0123456789abcdef-graphq");
    static final String RUN = HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
    static final List<World.Node> NODES = new ArrayList<>();
    static String lib, open, closed, empty, visibleV, churnV, heldV, secretV, secret2V, vault, shredV;
    static final String SAYS = "https://ns.test.example/gl#says", NEXT = "https://ns.test.example/gl#next";
    /** A resource no Edition owns, which statements in several slices point at: a path may meet there, and must not go on through a hidden one. */
    static final String SHARED = "urn:test:gl:shared";
    static final String ALL = "SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }";

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    GraphStores stores;
    @Autowired
    GraphScopes scopes;
    @Autowired
    com.ash.suci.persistence.PgEditionKeys editionKeys;
    @Autowired
    GraphShreds shreds;
    @LocalServerPort
    int port;

    static String node(PgDirectory dir, String rdn, String parent, NodeType type, String name) {
        String token = "QX" + RUN + Integer.toHexString(NODES.size() + 10);
        String full = name + " " + token;
        String cn = rdn + "=" + full + (parent == null ? "" : "," + parent);
        dir.add(CallNumber.parse(cn), type, full);
        NODES.add(new World.Node(cn, type.name(), full, token));
        return cn;
    }

    static SparqlStoreEndpoint endpoint;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        endpoint = new SparqlStoreEndpoint();
        registry.add("suci.graph.provider", () -> "sparql");
        registry.add("suci.graph.options.query-endpoint", () -> endpoint.query().toString());
        registry.add("suci.graph.options.update-endpoint", () -> endpoint.update().toString());
        registry.add("suci.graph.options.log-retention-days", () -> "1");
        // the relay waits for the server-wide snapshot horizon: on the relay's own PostgreSQL when there is one
        F.database(registry, System.getenv().getOrDefault("SUCI_TEST_RELAY_DB_URL", System.getenv("SUCI_TEST_DB_URL")), "suci_graphq_", "graphq-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            lib = node(dir, "o", null, NodeType.LIBRARY, "Glass Bank");
            open = node(dir, "ou", lib, NodeType.WING, "Open");
            String shelf = node(dir, "ou", open, NodeType.STACK, "Shelf");
            visibleV = node(dir, "cn", shelf, NodeType.VOLUME, "Visible");
            churnV = node(dir, "cn", shelf, NodeType.VOLUME, "Churn");
            heldV = node(dir, "cn", shelf, NodeType.VOLUME, "Held");
            closed = node(dir, "ou", lib, NodeType.WING, "Closed");
            String locked = node(dir, "ou", closed, NodeType.STACK, "Locked");
            secretV = node(dir, "cn", locked, NodeType.VOLUME, "Secret");
            secret2V = node(dir, "cn", locked, NodeType.VOLUME, "Secret Two");
            empty = node(dir, "ou", lib, NodeType.WING, "Empty");
            vault = "o=Vault " + RUN;                       // shredding is probed in a Library of its own
            dir.add(CallNumber.parse(vault), NodeType.LIBRARY, "Vault");
            dir.add(CallNumber.parse("ou=Wing," + vault), NodeType.WING, "Wing");
            dir.add(CallNumber.parse("ou=Stack,ou=Wing," + vault), NodeType.STACK, "Stack");
            shredV = "cn=Shred,ou=Stack,ou=Wing," + vault;
            dir.add(CallNumber.parse(shredV), NodeType.VOLUME, "Shred");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minus(1, ChronoUnit.HOURS);
            for (String[] p : List.of(new String[] {"wes", "writer", lib}, new String[] {"root", "admin", lib}, new String[] {"rita", "reader", open},
                    new String[] {"cleo", "curator", open}, new String[] {"tess", "reader", closed}, new String[] {"nora", "reader", empty},
                    new String[] {"noah", null, null}, new String[] {"gone", "reader", open}, new String[] {"vic", "writer", vault},
                    new String[] {"vera", "reader", vault})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                if (p[1] != null) {
                    ac.assignRole(p[0], p[1], CallNumber.parse(p[2]), before, "setup");
                }
            }
            PgPeople people = new PgPeople(ds);
            people.add("gl-bot", "AGENT", "Rita's assistant", null, "rita");
            ac.assignRole("gl-bot", "reader", CallNumber.parse(lib), before, "setup");
            ac.addPrincipal("gl-scim", PrincipalKind.SERVICE, "The IdP's SCIM client");
            ac.assignRole("gl-scim", "provisioner", null, before, "setup");
            people.setActive("gone", false);
            // an agent whose sponsor has left: its own card is the whole Library and its own login still works, but it may read nothing
            ac.addPrincipal("sid", PrincipalKind.USER, "sid");
            ac.assignRole("sid", "reader", CallNumber.parse(open), before, "setup");
            people.add("gl-orphan", "AGENT", "Sid's assistant", null, "sid");
            ac.assignRole("gl-orphan", "reader", CallNumber.parse(lib), before, "setup");
            people.setActive("sid", false);
            ac.addPrincipal("gl-aud", PrincipalKind.USER, "gl-aud");               // verifies the shred; not an actor of the suite
            ac.assignRole("gl-aud", "auditor", null, before, "setup");
        });
    }

    @AfterAll
    static void cleanUp() throws Exception {
        if (endpoint != null) {
            endpoint.close();
        }
        F.cleanUp();
    }

    /** Waits until the relay has carried every committed outbox change to the store (its recorded position reaches the outbox's top). */
    static void awaitRelay() throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(90);
        while (true) {
            long top = Long.parseLong(F.sql("SELECT coalesce(max(position), 0) FROM suci.graph_outbox").getFirst());
            long at = Long.parseLong(F.sql("SELECT coalesce(max(position), 0) FROM suci.graph_positions WHERE provider = 'sparql'").getFirst());
            if (at >= top) {
                return;
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the relay did not reach outbox position " + top + " (it is at " + at + ")");
            }
            Thread.sleep(100);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------- the world

    static List<World.Edition> editions;
    static Map<String, JsonNode> published;
    static World world;

    record Pub(String key, String volume, String canary, String effectiveAt, String state, boolean inEffect) {
    }

    synchronized void world() throws Exception {
        if (world != null) {
            return;
        }
        published = new LinkedHashMap<>();
        editions = new ArrayList<>();
        F.kg("gl", "Glass KG", lib, "https://ns.test.example/gl");
        List<Pub> plan = List.of(new Pub("visible", visibleV, canary("visible"), null, "DONE", true),
                new Pub("churn1", churnV, canary("churn1"), null, "DONE", false), new Pub("churn2", churnV, canary("churn2"), null, "DONE", true),
                new Pub("churn3", churnV, canary("churn3"), Instant.now().plus(365, ChronoUnit.DAYS).toString(), "DONE", false),
                new Pub("held1", heldV, canary("held1"), null, "DONE", true), new Pub("secret", secretV, canary("secret"), null, "DONE", true));
        for (Pub p : plan) {
            add(p, GraphFixture.text("Doc " + p.key(), p.canary()));
        }
        // a held Edition: an ontology bound at Held, and an Edition of a class it does not have
        String ont = "https://ns.test.example/gl-" + RUN, ontV = ont + "/1";
        String owl = "<" + ont + "> a <http://www.w3.org/2002/07/owl#Ontology> ; <http://www.w3.org/2002/07/owl#versionIRI> <" + ontV + "> .";
        String shacl = "<urn:test:gl-shape> a <http://www.w3.org/ns/shacl#NodeShape> .", linkml = "id: " + ont;
        ObjectNode bundle = F.json.createObjectNode().put("format", "suci-ontology-bundle/1").put("ontologyIri", ont).put("versionIri", ontV)
                .put("version", "1").put("title", "Glass").put("linkml", linkml).put("owl", owl).put("shacl", shacl);
        bundle.putObject("sha256").put("linkml", com.ash.suci.ontology.OntologyBundle.sha256(linkml))
                .put("owl", com.ash.suci.ontology.OntologyBundle.sha256(owl)).put("shacl", com.ash.suci.ontology.OntologyBundle.sha256(shacl));
        mvc.perform(post("/api/v1/ontologies").header("Authorization", F.bearer("root")).contentType(MediaType.APPLICATION_JSON).content(bundle.toString()))
                .andExpect(status().isCreated());
        mvc.perform(put("/api/v1/stacks/ontologies").header("Authorization", F.bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"" + heldV + "\",\"ontologyIri\":\"" + ont + "\",\"versionIri\":\"" + ontV + "\"}")).andExpect(status().isOk());
        Pub held2 = new Pub("held2", heldV, canary("held2"), null, "HELD", false);
        add(held2, GraphFixture.text("Doc held2", held2.canary()).replace("---\ntitle:", "---\ntype: Spaceship\ntitle:"));
        // three slices point at one shared resource: a path out to it and back (next/^next) may come back only through what Rita reads
        slice("visible", new String[] {"#a", NEXT, SHARED});
        slice("secret", new String[] {"#b", NEXT, SHARED});
        slice("churn2", new String[] {"#c", NEXT, SHARED});
        Map<String, String> auth = new HashMap<>();
        for (String u : List.of("rita", "cleo", "tess", "nora", "noah", "gone", "gl-bot", "gl-orphan")) {
            auth.put(u, F.bearer(u));
        }
        auth.put("gl-scim", "Bearer " + new PgPeople(ds).issueKey("gl-scim", "leak", 1, "setup").token());
        Set<String> none = Set.of(), openReads = Set.of(visibleV, churnV, heldV);
        List<World.Actor> actors = List.of(
                new World.Actor("rita", auth.get("rita"), true, Set.of(open), none, openReads, none, none, false),
                new World.Actor("cleo", auth.get("cleo"), true, Set.of(open), none, openReads, openReads, openReads, false),
                new World.Actor("tess", auth.get("tess"), true, Set.of(closed), none, Set.of(secretV, secret2V), none, none, false),
                new World.Actor("nora", auth.get("nora"), true, Set.of(empty), none, none, none, none, false),
                new World.Actor("noah", auth.get("noah"), true, none, none, none, none, none, false),
                new World.Actor("gl-bot", auth.get("gl-bot"), true, Set.of(open), none, openReads, none, none, false),
                new World.Actor("gl-orphan", auth.get("gl-orphan"), true, none, none, none, none, none, false),
                new World.Actor("gone", auth.get("gone"), false, none, none, none, none, none, false),
                new World.Actor("gl-scim", auth.get("gl-scim"), true, none, none, none, none, none, false, none, true, null));
        awaitRelay();
        world = new World(List.copyOf(NODES), List.of(), actors, List.of());
    }

    /** The world with every Edition published so far (a test may add hidden ones). */
    World now() {
        return new World(world.nodes(), List.copyOf(editions), world.actors(), List.of());
    }

    static String canary(String key) {
        return "CANARY" + RUN + "X" + key;
    }

    void add(Pub p, String text) throws Exception {
        JsonNode r = F.publish(mvc, "wes", p.volume(), text, p.effectiveAt(), p.state());
        published.put(p.key(), r);
        editions.add(new World.Edition(p.volume(), r.path("cardId").asText(), r.path("edition").asText(), p.canary(), p.inEffect()));
        slice(p.key(), new String[] {"#s", SAYS, "SLICE " + p.canary()});
    }

    /** One statement into the Edition's slice of the KG {@code gl} (made with its first); "#x" and "key#x" name resources inside an Edition. */
    void slice(String key, String[] st) throws Exception {
        sliceChange(key, st, true);
    }

    void sliceChange(String key, String[] st, boolean add) throws Exception {
        JsonNode r = published.get(key);
        String iri = r.path("graph").asText();
        String s = st[0].startsWith("#") ? iri + st[0] : st[0];
        String o = st[2];
        if (o.contains("#") && published.containsKey(o.substring(0, o.indexOf('#')))) {
            o = published.get(o.substring(0, o.indexOf('#'))).path("graph").asText() + o.substring(o.indexOf('#'));
        }
        List<String[]> one = List.<String[]>of(new String[] {s, st[1], o});
        if (sliced.add(key)) {
            F.slice(ds, stores, "gl", r.path("cardId").asText(), iri, one);
        } else {
            F.sliceChange(ds, stores, "gl", r.path("cardId").asText(), iri, one, add);
        }
        awaitRelay();
    }

    static final Set<String> sliced = java.util.concurrent.ConcurrentHashMap.newKeySet();

    LeakageSuite.GraphProbe probe() {
        return new LeakageSuite.GraphProbe() {
            @Override
            public Map<String, String> graphs(World.Actor a) {
                Instant now = Instant.now();
                var reader = scopes.forReader(a.name(), now, now);
                if (reader.rule().isEmpty()) {
                    return Map.of();
                }
                Map<String, StringBuilder> out = new TreeMap<>();
                try (Solutions s = stores.reader().select(SparqlParser.parse(ALL).plan(), new GraphScope(reader.rule().get(), now, a.name(), null),
                        QueryLimits.DEFAULT)) {
                    while (s.hasNext()) {
                        Map<String, Term> row = s.next();
                        out.computeIfAbsent(((Term.Iri) row.get("g")).value(), k -> new StringBuilder()).append(row.get("s")).append(' ')
                                .append(row.get("p")).append(' ').append(row.get("o")).append('\n');
                    }
                }
                Map<String, String> text = new TreeMap<>();
                out.forEach((g, b) -> text.put(g, b.toString()));
                return text;
            }

            @Override
            public String graphOf(World.Edition e) {
                return EditionService.graphUri(e.editionDn());
            }

            @Override
            public Set<String> slicesOf(World.Edition e) {
                return Set.of("urn:kg:gl/" + e.cardId());
            }
        };
    }

    // --------------------------------------------------------------------------------------------------------------------------- tests

    @Test
    void theSuiteFindsNothingAndItsControlFindsAPlantedLeak() throws Exception {
        world();
        URI base = URI.create("http://localhost:" + port);
        LeakageSuite.Report report = new LeakageSuite(base, now(), probe()).knownNow().runGraph();
        java.nio.file.Files.writeString(java.nio.file.Path.of("target", "leakage-graph-sparql-report.md"), report.markdown());
        System.out.println("leakage suite v3 (graph, sparql store): " + report.probes() + " probes, " + report.findings().size() + " findings");
        assertTrue(report.clean(), report.markdown().lines().limit(60).collect(java.util.stream.Collectors.joining("\n")));
        assertTrue(report.probes() > 300, "the suite ran: " + report.probes() + " probes");

        // the control, first as the suite has always done it: told Rita reads nothing, it must find what she does read
        World.Actor rita = world.actors().getFirst();
        World.Actor blind = new World.Actor("rita", rita.authorization(), true, rita.scopes(), Set.of(), Set.of(), Set.of(), Set.of(), false);
        LeakageSuite.Report told = new LeakageSuite(base, new World(world.nodes(), List.copyOf(editions), List.of(blind), List.of()), probe()).knownNow().runGraph();
        assertTrue(told.count(LeakageSuite.Kind.GRAPH) >= 6, told.markdown());

        // then a real leak, planted in the data: the secret Edition's text copied into the slice of an Edition Rita reads. The suite must
        // find it over REST, MCP and the explorer, for Rita and for her agent, and not for Tess, who may read the secret.
        String secretCanary = canary("secret");
        slice("visible", new String[] {"", SAYS, "copied from Closed: " + secretCanary});
        try {
            LeakageSuite.Report planted = new LeakageSuite(base, now(), probe()).knownNow().runGraph();
            long content = planted.findings().stream().filter(f -> f.kind() == LeakageSuite.Kind.CONTENT && f.actor().equals("rita")).count();
            long viaMcp = planted.findings().stream().filter(f -> f.kind() == LeakageSuite.Kind.CONTENT && f.probe().startsWith("MCP")).count();
            long viaExplorer = planted.findings().stream().filter(f -> f.kind() == LeakageSuite.Kind.CONTENT && f.probe().contains("/graph/node")).count();
            assertTrue(content >= 3 && viaMcp >= 1 && viaExplorer >= 1, "the planted leak is found over REST, MCP and the explorer:\n" + planted.markdown());
            assertTrue(planted.findings().stream().anyMatch(f -> f.actor().equals("gl-bot")), "and by the agent:\n" + planted.markdown());
            assertTrue(planted.findings().stream().noneMatch(f -> f.actor().equals("tess")), "tess may read it:\n" + planted.markdown());
        } finally {
            sliceChange("visible", new String[] {"", SAYS, "copied from Closed: " + secretCanary}, false);
        }
        assertTrue(new LeakageSuite(base, now(), probe()).knownNow().runGraph().clean(), "the plant is gone");
    }

    @Test
    void theStoreHoldsTheGraphsAndTheCatalogueDoesNot() throws Exception {
        world();
        assertTrue(endpoint.containing(canary("secret")) > 0, "the relay carried the Editions to the store");
        assertEquals("0", F.sql("SELECT count(*) FROM suci.rdf_quads").getFirst(), "no statement is kept in PostgreSQL");
    }

    @Test
    void aStoreThatIgnoresTheQueryDatasetIsCaughtByTheProbeAndRefusesEveryRead() throws Exception {
        world();
        assertTrue(stores.healthy());
        endpoint.ignoresFrom = true;
        try {
            assertFalse(stores.healthy(), "the probe fires");
            for (String who : List.of("rita", "tess", "gl-bot")) {
                var r = F.query(mvc, who, F.body(ALL)).andReturn().getResponse();
                assertTrue(r.getStatus() >= 500, who + ": " + r.getStatus());
                String text = r.getContentAsString();
                assertFalse(text.contains("CANARY"), who + ": " + text);
            }
            var r = mvc.perform(get("/api/v1/graph/node").param("iri", published.get("visible").path("graph").asText())
                    .header("Authorization", F.bearer("rita"))).andReturn().getResponse();
            assertFalse(r.getContentAsString().contains(canary("secret")), r.getContentAsString());
        } finally {
            endpoint.ignoresFrom = false;
        }
        assertTrue(stores.healthy(), "corrected, the next check lifts the refusal");
        F.query(mvc, "rita", F.body(ALL)).andExpect(status().isOk());
    }

    @Test
    void aShredIsConfirmedOnceTheStoreHasTheDropAndNothingOfItIsLeftThere() throws Exception {
        JsonNode s = F.publish(mvc, "vic", shredV, GraphFixture.text("Doc shred", "SHRED-CANARY-" + RUN), null, "DONE");
        awaitRelay();
        assertTrue(endpoint.containing("SHRED-CANARY-" + RUN) > 0, "the Edition is in the store");
        String keyId = s.path("keyId").asText();
        com.ash.suci.app.ShredApproval.destroy(editionKeys, ds, keyId, "key-custodian");
        awaitRelay();
        GraphShreds.Confirmation c = shreds.of(keyId).orElseThrow();
        assertTrue(c.dropPosition() > 0 && c.confirmed(), c.toString());
        assertEquals(0, endpoint.containing("SHRED-CANARY-" + RUN), "nothing of the shredded Edition is left in the store");
        JsonNode v = F.read(mvc.perform(get("/api/v1/editions/" + s.path("cardId").asText() + "/verify").header("Authorization", F.bearer("gl-aud")))
                .andExpect(status().isOk()));
        assertEquals("SHRED_CONFIRMED", v.path("graphStore").asText(), v.toString());
    }
}
