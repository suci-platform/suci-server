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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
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
import org.junit.jupiter.api.Tag;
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
 * Leakage suite v3 (Sprint 9): the graph's surface (SPARQL over REST and MCP, the explorer, {@code under}, constant graphs, Domain KG
 * slices) probed by every actor of a small Library, with 0 findings, and a control that still finds a planted leak. Beside the suite: adding
 * hidden data changes nothing a reader gets (rows, the truncated flag, error bodies), selectors never widen, and a hidden term cannot be
 * told from a nonexistent one by how long the answer takes (Kolmogorov-Smirnov, p &gt; 0.01).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class GraphLeakageServerTest {

    static final GraphFixture F = new GraphFixture("test-token-secret-0123456789abcdef-graphl");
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

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_graphl_", "graphl-1", ds -> {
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
        });
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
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
        LeakageSuite.Report report = new LeakageSuite(base, now(), probe()).runGraph();
        java.nio.file.Files.writeString(java.nio.file.Path.of("target", "leakage-graph-report.md"), report.markdown());
        System.out.println("leakage suite v3 (graph): " + report.probes() + " probes, " + report.findings().size() + " findings");
        assertTrue(report.clean(), report.markdown().lines().limit(60).collect(java.util.stream.Collectors.joining("\n")));
        assertTrue(report.probes() > 300, "the suite ran: " + report.probes() + " probes");

        // the control, first as the suite has always done it: told Rita reads nothing, it must find what she does read
        World.Actor rita = world.actors().getFirst();
        World.Actor blind = new World.Actor("rita", rita.authorization(), true, rita.scopes(), Set.of(), Set.of(), Set.of(), Set.of(), false);
        LeakageSuite.Report told = new LeakageSuite(base, new World(world.nodes(), List.copyOf(editions), List.of(blind), List.of()), probe()).runGraph();
        assertTrue(told.count(LeakageSuite.Kind.GRAPH) >= 6, told.markdown());

        // then a real leak, planted in the data: the secret Edition's text copied into the slice of an Edition Rita reads. The suite must
        // find it over REST, MCP and the explorer, for Rita and for her agent, and not for Tess, who may read the secret.
        String secretCanary = canary("secret");
        slice("visible", new String[] {"", SAYS, "copied from Closed: " + secretCanary});
        try {
            LeakageSuite.Report planted = new LeakageSuite(base, now(), probe()).runGraph();
            long content = planted.findings().stream().filter(f -> f.kind() == LeakageSuite.Kind.CONTENT && f.actor().equals("rita")).count();
            long viaMcp = planted.findings().stream().filter(f -> f.kind() == LeakageSuite.Kind.CONTENT && f.probe().startsWith("MCP")).count();
            long viaExplorer = planted.findings().stream().filter(f -> f.kind() == LeakageSuite.Kind.CONTENT && f.probe().contains("/graph/node")).count();
            assertTrue(content >= 3 && viaMcp >= 1 && viaExplorer >= 1, "the planted leak is found over REST, MCP and the explorer:\n" + planted.markdown());
            assertTrue(planted.findings().stream().anyMatch(f -> f.actor().equals("gl-bot")), "and by the agent:\n" + planted.markdown());
            assertTrue(planted.findings().stream().noneMatch(f -> f.actor().equals("tess")), "tess may read it:\n" + planted.markdown());
        } finally {
            sliceChange("visible", new String[] {"", SAYS, "copied from Closed: " + secretCanary}, false);
        }
        assertTrue(new LeakageSuite(base, now(), probe()).runGraph().clean(), "the plant is gone");
    }

    @Test
    void addingHiddenDataChangesNothingAReaderGets() throws Exception {
        world();
        String at = Instant.now().minusSeconds(1).toString();
        List<ObjectNode> asks = new ArrayList<>();
        for (int limit : List.of(3, 10_000)) {
            asks.add(F.body(ALL).put("limit", limit));
            asks.add(F.body("SELECT ?s ?o WHERE { ?s <" + SAYS + "> ?o } ORDER BY ?o").put("limit", limit));
        }
        String secretGraph = published.get("secret").path("graph").asText();
        asks.add(F.body("SELECT ?s ?p ?o WHERE { GRAPH <" + secretGraph + "> { ?s ?p ?o } }"));
        asks.add(F.body("SELECT ?s WHERE { ?s <" + SAYS + ">+ ?o }"));          // a path, answered since lane B: hidden statements never extend it
        asks.add(F.body("ASK { GRAPH <urn:kg:gl/" + published.get("secret").path("cardId").asText() + "> { ?s ?p ?o } }"));
        List<ObjectNode> errors = List.of(F.body("SELECT ?s WHERE { ?s ?p }"), F.body("SELECT ?s WHERE { GRAPH <" + secretGraph + "> { ?s ?p ?o } MINUS { ?s ?p 1 } }"),
                F.body(ALL).put("under", secretV), F.body(ALL).put("under", "cn=Nothing," + closed),
                F.body("SELECT ?s WHERE { ?s ?p ?o FILTER(regex(?o, \"CANARY\")) }"));
        for (ObjectNode b : asks) {
            b.put("validAt", at).put("knownAt", at);
        }
        Map<String, String> before = answers("rita", asks, errors);
        before.putAll(otherDoors("rita"));
        JsonNode kgs = F.read(mvc.perform(get("/api/v1/graph/kgs").header("Authorization", F.bearer("rita"))).andExpect(status().isOk()));
        assertEquals(1, kgs.path("kgs").size(), kgs.toString());
        JsonNode gl = kgs.path("kgs").path(0);
        // its route names an ontology bound nowhere, so the list names no route (only routes bound where the reader may read)
        assertEquals("gl|urn:kg:gl|Glass KG|" + lib + "|[]", gl.path("slug").asText() + "|" + gl.path("iri").asText() + "|"
                + gl.path("displayName").asText() + "|" + gl.path("node").asText() + "|" + gl.path("routes"));
        assertFalse(kgs.path("truncated").asBoolean());
        assertEquals(0, F.read(mvc.perform(get("/api/v1/graph/kgs").header("Authorization", F.bearer("nora"))).andExpect(status().isOk()))
                .path("kgs").size(), "nobody who reads no slice is told the KG exists");
        // more hidden data: another Edition of Closed, with its slice, and statements that would match every query above
        Pub more = new Pub("secret2", secret2V, canary("secret2"), null, "DONE", true);
        add(more, GraphFixture.text("Doc secret2", more.canary()));
        for (int i = 0; i < 20; i++) {
            slice("secret2", new String[] {"#x" + i, SAYS, "hidden " + i});
        }
        Map<String, String> after = answers("rita", asks, errors);
        after.putAll(otherDoors("rita"));
        assertEquals(before, after);
        assertTrue(before.values().stream().anyMatch(v -> v.contains("\"truncated\":true")), "a cut answer is among them: " + before);
        assertTrue(after.values().stream().noneMatch(v -> v.contains(canary("secret"))));
    }

    /** What the explorer, the KG list and MCP answer {@code who}, queryIds taken out, keyed by what was asked. */
    Map<String, String> otherDoors(String who) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        String visible = published.get("visible").path("graph").asText();
        String secret = published.get("secret").path("graph").asText();
        for (String iri : List.of(visible, visible + "#s", secret, secret + "#s", "urn:test:gl:nothing")) {
            for (String dir : List.of("both", "in")) {
                var r = mvc.perform(get("/api/v1/graph/node").param("iri", iri).param("dir", dir).param("limit", "1").header("Authorization", F.bearer(who)))
                        .andReturn().getResponse();
                ObjectNode a = (ObjectNode) F.json.readTree(r.getContentAsString());
                a.remove("queryId");
                a.remove("validAt");
                out.put("node " + dir + " " + iri, r.getStatus() + " " + a.toString().replace(secret, "<iri>").replace("urn:test:gl:nothing", "<iri>"));
            }
        }
        out.put("kgs", mvc.perform(get("/api/v1/graph/kgs").header("Authorization", F.bearer(who))).andReturn().getResponse().getContentAsString());
        for (String q : List.of("SELECT ?s ?o WHERE { ?s <" + SAYS + "> ?o } ORDER BY ?o", "SELECT ?s WHERE { GRAPH <" + secret + "> { ?s ?p ?o } }")) {
            JsonNode r = mcpTool(who, "query_graph", Map.of("sparql", q, "limit", 2));
            ObjectNode a = (ObjectNode) F.json.readTree(r.path("content").path(0).path("text").asText());
            a.remove("queryId");
            a.remove("validAt");
            a.remove("knownAt");
            out.put("mcp " + q, a.toString());
        }
        return out;
    }

    /** One MCP tool call over HTTP, as {@code who}: the JSON-RPC result. */
    JsonNode mcpTool(String who, String tool, Map<String, Object> args) throws Exception {
        String call = F.json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/call", "params", Map.of("name", tool, "arguments", args)));
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/mcp")).header("Authorization", F.bearer(who))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(call)).build();
        String body = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString()).body().strip();
        if (!body.startsWith("{")) {
            body = body.lines().filter(l -> l.startsWith("data:")).findFirst().orElse("data:{}").substring(5).strip();
        }
        return F.json.readTree(body).path("result");
    }

    /** Each answer as Rita gets it, its queryId taken out, keyed by what was asked. */
    Map<String, String> answers(String who, List<ObjectNode> asks, List<ObjectNode> errors) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        for (ObjectNode b : asks) {
            ObjectNode a = (ObjectNode) F.read(F.query(mvc, who, b).andExpect(status().isOk()));
            a.remove("queryId");
            out.put(b.toString(), a.toString());
        }
        for (ObjectNode b : errors) {
            var r = F.query(mvc, who, b).andReturn().getResponse();
            ObjectNode a = (ObjectNode) F.json.readTree(r.getContentAsString());
            a.remove("queryId");
            out.put(b.toString(), r.getStatus() + " " + a.toString().replace(secretV, "<under>").replace("cn=Nothing," + closed, "<under>"));
        }
        return out;
    }

    // ---------------------------------------------------------------------------------------------------------------- the explorer

    static final String HAS = "urn:test:gl:has", HUB = "urn:test:gl:hub", T1 = "urn:test:gl:T1", T2 = "urn:test:gl:T2";
    static final String RDF_TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";

    /** One explorer answer as {@code who} gets it: status, then the body with its queryId taken out and the asked IRI made anonymous. */
    String explore(String who, String path, String iri) throws Exception {
        var r = mvc.perform(get(java.net.URI.create(path + (path.contains("?") ? "&" : "?") + "iri=" + java.net.URLEncoder.encode(iri, java.nio.charset.StandardCharsets.UTF_8)))
                .header("Authorization", F.bearer(who))).andReturn().getResponse();
        JsonNode n = F.json.readTree(r.getContentAsString());
        if (n instanceof ObjectNode o) {
            o.remove("queryId");
        }
        return r.getStatus() + " " + n.toString().replace(iri, "<iri>");
    }

    JsonNode exploreOk(String who, String path, String iri) throws Exception {
        return F.json.readTree(mvc.perform(get(java.net.URI.create(path + "&iri=" + java.net.URLEncoder.encode(iri, java.nio.charset.StandardCharsets.UTF_8)))
                .header("Authorization", F.bearer(who))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    static Set<String> iris(JsonNode nodes) {
        Set<String> out = new java.util.TreeSet<>();
        nodes.forEach(n -> out.add(n.path("iri").asText()));
        return out;
    }

    @Test
    void theNeighbourhoodIsOnlyWhatTheCallerMayReadAndHiddenOnesChangeNothing() throws Exception {
        world();
        String a = published.get("visible").path("graph").asText() + "#a";
        String b = published.get("secret").path("graph").asText() + "#b";
        String c = published.get("churn2").path("graph").asText() + "#c";
        JsonNode rita = exploreOk("rita", "/api/v1/graph/neighbourhood?hops=2", a);
        assertEquals(new java.util.TreeSet<>(Set.of(a, SHARED, c)), iris(rita.path("nodes")), rita.toString());
        assertFalse(rita.toString().contains(b), "a hidden neighbour is not met");
        for (JsonNode n : rita.path("nodes")) {
            if (n.path("iri").asText().equals(SHARED)) {
                assertEquals(2, n.path("degreeInScope").asInt(), "the hidden edge into the shared resource is not counted: " + n);
            }
        }
        JsonNode tess = exploreOk("tess", "/api/v1/graph/neighbourhood?hops=2", b);
        assertEquals(new java.util.TreeSet<>(Set.of(b, SHARED)), iris(tess.path("nodes")), tess.toString());
        assertFalse(tess.toString().contains(a), "the other side sees only its own");
        // a hidden node is the very 404 of one that does not exist, in both doors
        String hidden = published.get("secret").path("graph").asText(), ghost = hidden.substring(0, hidden.length() - 2) + "@9";
        for (String who : List.of("rita", "gl-bot")) {
            for (String path : List.of("/api/v1/graph/neighbourhood?hops=3", "/api/v1/graph/expand?group=untyped", "/api/v1/graph/expand?group=t:" +
                    java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(T1.getBytes()))) {
                String h = explore(who, path, hidden), g = explore(who, path, ghost);
                assertTrue(h.startsWith("404 "), who + " " + path + ": " + h);
                assertEquals(g, h, who + " " + path);
            }
        }
        // the same under hidden data added: more neighbours, a hub, and a group of hidden leaves
        List<String[]> hiddenStatements = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            hiddenStatements.add(new String[] {"urn:test:gl:hid" + i, NEXT, SHARED});
            hiddenStatements.add(new String[] {"urn:test:gl:hid" + i, RDF_TYPE, T1});
            hiddenStatements.add(new String[] {HUB, HAS, "urn:test:gl:hid" + i});
        }
        Map<String, String> before = new LinkedHashMap<>();
        for (String iri : List.of(a, SHARED, c, HUB)) {
            for (String hops : List.of("1", "2", "3")) {
                before.put(iri + hops, explore("rita", "/api/v1/graph/neighbourhood?hops=" + hops + "&limit=2000", iri));
            }
            before.put(iri + "x", explore("rita", "/api/v1/graph/expand?group=untyped", iri));
        }
        F.sliceChange(ds, stores, "gl", published.get("secret").path("cardId").asText(), published.get("secret").path("graph").asText(), hiddenStatements, true);
        try {
            Map<String, String> after = new LinkedHashMap<>();
            for (String iri : List.of(a, SHARED, c, HUB)) {
                for (String hops : List.of("1", "2", "3")) {
                    after.put(iri + hops, explore("rita", "/api/v1/graph/neighbourhood?hops=" + hops + "&limit=2000", iri));
                }
                after.put(iri + "x", explore("rita", "/api/v1/graph/expand?group=untyped", iri));
            }
            assertEquals(before, after, "hidden neighbours changed an answer");
            JsonNode tessShared = exploreOk("tess", "/api/v1/graph/neighbourhood?hops=1", SHARED);
            assertEquals(32, tessShared.path("nodes").size(), "Tess does see them: " + tessShared);
        } finally {
            F.sliceChange(ds, stores, "gl", published.get("secret").path("cardId").asText(), published.get("secret").path("graph").asText(), hiddenStatements, false);
        }
    }

    @Test
    void crowdedNeighbourhoodsGroupLeavesByTypeWithCountsInScope() throws Exception {
        world();
        String card = published.get("visible").path("cardId").asText(), iri = published.get("visible").path("graph").asText();
        String hubCard = published.get("churn2").path("cardId").asText(), hubGraph = published.get("churn2").path("graph").asText();
        List<String[]> visibleLeaves = new ArrayList<>(), hiddenLeaves = new ArrayList<>();
        for (int i = 0; i < 320; i++) {
            String leaf = "urn:test:gl:leaf" + i;
            visibleLeaves.add(new String[] {"urn:test:gl:crowd", HAS, leaf});
            if (i < 200) {
                visibleLeaves.add(new String[] {leaf, RDF_TYPE, T1});
            } else if (i < 300) {
                visibleLeaves.add(new String[] {leaf, RDF_TYPE, T2});
            }
        }
        for (int i = 0; i < 15; i++) {
            hiddenLeaves.add(new String[] {"urn:test:gl:crowd", HAS, "urn:test:gl:shy" + i});
            hiddenLeaves.add(new String[] {"urn:test:gl:shy" + i, RDF_TYPE, T1});
        }
        String crowd = "urn:test:gl:crowd";
        F.sliceChange(ds, stores, "gl", card, iri, visibleLeaves, true);
        F.sliceChange(ds, stores, "gl", published.get("secret").path("cardId").asText(), published.get("secret").path("graph").asText(), hiddenLeaves, true);
        try {
            JsonNode n = exploreOk("rita", "/api/v1/graph/neighbourhood?limit=2000", crowd);
            assertEquals(List.of(crowd), new ArrayList<>(iris(n.path("nodes"))), "leaves are grouped above 300 nodes: " + n.path("nodes").size());
            assertEquals(320, n.path("nodes").get(0).path("degreeInScope").asInt());
            Map<String, Integer> counts = new HashMap<>();
            n.path("groups").forEach(g -> counts.put(g.path("type").asText("untyped"), g.path("count").asInt()));
            assertEquals(Map.of(T1, 200, T2, 100, "untyped", 20), counts, "no hidden leaf is counted: " + n.path("groups"));
            assertFalse(n.path("truncated").asBoolean());
            assertTrue(n.path("next").isNull());
            String t1 = n.path("groups").findValuesAsText("groupId").stream().filter(x -> x.startsWith("t:")).filter(x ->
                    new String(java.util.Base64.getUrlDecoder().decode(x.substring(2))).equals(T1)).findFirst().orElseThrow();
            Set<String> seen = new java.util.TreeSet<>();
            String cursor = "";
            int pages = 0;
            while (cursor != null) {
                JsonNode page = exploreOk("rita", "/api/v1/graph/expand?limit=80&group=" + t1 + (cursor.isEmpty() ? "" : "&cursor=" + cursor), crowd);
                assertEquals(200, page.path("count").asInt());
                seen.addAll(iris(page.path("nodes")));
                page.path("nodes").forEach(x -> assertEquals(1, x.path("degreeInScope").asInt()));
                cursor = page.path("next").isNull() ? null : page.path("next").asText();
                pages++;
            }
            assertEquals(3, pages);
            assertEquals(200, seen.size());
            assertTrue(seen.stream().noneMatch(x -> x.contains("shy")));
            // Tess reads the hidden leaves only: her picture is not grouped and has just them
            JsonNode t = exploreOk("tess", "/api/v1/graph/neighbourhood?limit=2000", crowd);
            assertEquals(16, t.path("nodes").size());
            assertEquals(0, t.path("groups").size());
            // a group the node does not have is a 404
            F.read(mvc.perform(get(java.net.URI.create("/api/v1/graph/expand?group=" + t1 + "&iri=" + java.net.URLEncoder.encode(SHARED, java.nio.charset.StandardCharsets.UTF_8)))
                    .header("Authorization", F.bearer("rita"))).andExpect(status().isNotFound()));
            mvc.perform(get("/api/v1/graph/expand?group=bad&iri=" + crowd).header("Authorization", F.bearer("rita"))).andExpect(status().isBadRequest());
            mvc.perform(get("/api/v1/graph/neighbourhood?hops=4&iri=" + crowd).header("Authorization", F.bearer("rita"))).andExpect(status().isBadRequest());
            mvc.perform(get("/api/v1/graph/neighbourhood?limit=2001&iri=" + crowd).header("Authorization", F.bearer("rita"))).andExpect(status().isBadRequest());
            mvc.perform(get("/api/v1/graph/neighbourhood?iri=" + crowd)).andExpect(status().isUnauthorized());
            mvc.perform(get("/api/v1/graph/neighbourhood?iri=" + crowd).header("Authorization", F.bearer("gl-scim"))).andExpect(status().isForbidden());
        } finally {
            F.sliceChange(ds, stores, "gl", card, iri, visibleLeaves, false);
            F.sliceChange(ds, stores, "gl", published.get("secret").path("cardId").asText(), published.get("secret").path("graph").asText(), hiddenLeaves, false);
        }
    }

    @Test
    @Tag("timing")
    void aHiddenExplorerIriAndAMissingOneTakeTheSameTime() throws Exception {
        world();
        String hidden = published.get("secret").path("graph").asText();
        String ghost = hidden.substring(0, hidden.length() - 2) + "@9";
        HttpClient http = HttpClient.newHttpClient();
        String auth = F.bearer("rita");
        for (String path : List.of("/api/v1/graph/neighbourhood?hops=2&iri=", "/api/v1/graph/expand?group=untyped&iri=")) {
            sameTime("hidden vs missing explorer iri (" + path.substring(13, path.indexOf('?')) + ")", http, explorerGet(path, hidden, auth),
                    explorerGet(path, ghost, auth), 404);
        }
    }

    HttpRequest explorerGet(String path, String iri, String auth) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path + java.net.URLEncoder.encode(iri, java.nio.charset.StandardCharsets.UTF_8)))
                .header("Authorization", auth).GET().build();
    }

    @Test
    void selectorsNeverWiden() throws Exception {
        world();
        Set<String> base = graphs(F.read(F.query(mvc, "rita", F.body(ALL)).andExpect(status().isOk())));
        for (String graphsSel : List.of("editions", "domain", "all")) {
            for (List<String> kg : List.of(List.<String>of(), List.of("gl"), List.of("other"), List.of("gl", "other"))) {
                for (String under : Arrays.asList(null, lib, open, visibleV)) {
                    ObjectNode b = F.body(ALL).put("graphs", graphsSel);
                    kg.forEach(b.putArray("kg")::add);
                    if (under != null) {
                        b.put("under", under);
                    }
                    Set<String> got = graphs(F.read(F.query(mvc, "rita", b).andExpect(status().isOk())));
                    assertTrue(base.containsAll(got), b + " widened Rita's scope: " + got);
                }
            }
        }
        // and the agent, whose own card is the whole Library, gets its sponsor's whatever it names
        for (String under : List.of(lib, closed)) {
            var r = F.query(mvc, "gl-bot", F.body(ALL).put("under", under)).andReturn().getResponse();
            Set<String> got = r.getStatus() == 200 ? graphs(F.json.readTree(r.getContentAsString())) : Set.of();
            assertTrue(base.containsAll(got), under + ": " + got);
        }
        // a node its own card reaches but its sponsor's does not is not there for it: the very 404 of a node that does not exist
        String ghost = "ou=Nowhere," + lib;
        for (String who : List.of("gl-bot", "gl-orphan")) {
            for (String hiddenUnder : who.equals("gl-bot") ? List.of(closed, secretV) : List.of(open, closed)) {
                JsonNode h = F.read(F.query(mvc, who, F.body(ALL).put("under", hiddenUnder)).andExpect(status().isNotFound()));
                JsonNode g = F.read(F.query(mvc, who, F.body(ALL).put("under", ghost)).andExpect(status().isNotFound()));
                assertEquals(g.path("code"), h.path("code"));
                assertEquals(g.path("detail").asText().replace(ghost, "X"), h.path("detail").asText().replace(hiddenUnder, "X"), who + " " + hiddenUnder);
            }
        }
    }

    @Test
    void theGraphsAndKgSelectorsNarrow() throws Exception {
        world();
        Set<String> editionsOnly = graphs(F.read(F.query(mvc, "rita", F.body(ALL).put("graphs", "editions")).andExpect(status().isOk())));
        assertTrue(editionsOnly.stream().allMatch(g -> g.startsWith("urn:dn:")), editionsOnly.toString());
        Set<String> domainOnly = graphs(F.read(F.query(mvc, "rita", F.body(ALL).put("graphs", "domain")).andExpect(status().isOk())));
        assertTrue(!domainOnly.isEmpty() && domainOnly.stream().allMatch(g -> g.startsWith("urn:kg:gl/")), domainOnly.toString());
        ObjectNode other = F.body(ALL).put("graphs", "domain");
        other.putArray("kg").add("other");
        assertTrue(graphs(F.read(F.query(mvc, "rita", other).andExpect(status().isOk()))).isEmpty());
        // naming a KG without saying which graphs reads the Domain tier only
        ObjectNode named = F.body(ALL);
        named.putArray("kg").add("gl");
        assertEquals(domainOnly, graphs(F.read(F.query(mvc, "rita", named).andExpect(status().isOk()))));
    }

    @Test
    void aPathNeverHopsThroughAHiddenGraph() throws Exception {
        world();
        String a = published.get("visible").path("graph").asText() + "#a";
        JsonNode r = F.read(F.query(mvc, "rita", F.body("SELECT ?x WHERE { <" + a + "> <" + NEXT + ">/^<" + NEXT + "> ?x }")).andExpect(status().isOk()));
        Set<String> reached = new java.util.TreeSet<>();
        r.path("results").path("bindings").forEach(b -> reached.add(b.path("x").path("value").asText()));
        assertEquals(new java.util.TreeSet<>(Set.of(a, published.get("churn2").path("graph").asText() + "#c")), reached,
                "back from the shared resource only through Rita's graphs, never through Closed's");
    }

    @Test
    void slicesOfAShreddedEditionAreNeverReadEvenAsOfBeforeTheShred() throws Exception {
        JsonNode s = F.publish(mvc, "vic", shredV, GraphFixture.text("Doc shred", "SHRED-CANARY-" + RUN), null, "DONE");
        F.kg("vault" + RUN.toLowerCase(java.util.Locale.ROOT), "Vault KG", vault, "https://ns.test.example/vault");
        F.slice(ds, stores, "vault" + RUN.toLowerCase(java.util.Locale.ROOT), s.path("cardId").asText(), s.path("graph").asText(),
                List.<String[]>of(new String[] {"", SAYS, "SLICE SHRED-CANARY-" + RUN}));
        // the boundary is the database's own clock, which stamps the shred: no sleep and no skew between this JVM and PostgreSQL
        String beforeShred = F.sql("SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')").getFirst();
        assertTrue(F.read(F.query(mvc, "vera", F.body(ALL)).andExpect(status().isOk())).toString().contains("SHRED-CANARY-" + RUN));
        com.ash.suci.app.ShredApproval.destroy(editionKeys, ds, s.path("keyId").asText(), "key-custodian");
        for (ObjectNode b : List.of(F.body(ALL), F.body(ALL).put("knownAt", beforeShred).put("validAt", beforeShred))) {
            JsonNode a = F.read(F.query(mvc, "vera", b).andExpect(status().isOk()));
            assertFalse(a.toString().contains("SHRED-CANARY-" + RUN), b + ": " + a);
        }
    }

    @Test
    @Tag("timing")
    void aHiddenTermAndANonexistentOneTakeTheSameTime() throws Exception {
        world();
        String hidden = published.get("secret").path("graph").asText();                            // in rdf_terms, in Closed
        String ghost = hidden.substring(0, hidden.length() - 2) + "@9";                             // never written anywhere
        HttpClient http = HttpClient.newHttpClient();
        URI uri = URI.create("http://localhost:" + port + "/api/v1/graph/query");
        String auth = F.bearer("rita");
        String qHidden = F.body("SELECT ?p ?o WHERE { <" + hidden + "> ?p ?o }").toString();
        String qGhost = F.body("SELECT ?p ?o WHERE { <" + ghost + "> ?p ?o }").toString();
        sameTime("hidden vs nonexistent term", http, uri, auth, qHidden, qGhost, 200);
    }

    @Test
    @Tag("timing")
    void aHiddenUnderAndANonexistentOneTakeTheSameTime() throws Exception {
        world();
        HttpClient http = HttpClient.newHttpClient();
        URI uri = URI.create("http://localhost:" + port + "/api/v1/graph/query");
        String ghost = "cn=Ghost," + secretV.substring(secretV.indexOf(',') + 1);                  // beside the hidden Volume, never made
        for (String who : List.of("rita", "gl-bot")) {
            String qHidden = F.body(ALL).put("under", secretV).toString(), qGhost = F.body(ALL).put("under", ghost).toString();
            sameTime("hidden vs nonexistent under (" + who + ")", http, uri, F.bearer(who), qHidden, qGhost, 404);
        }
    }

    @Test
    @Tag("timing")
    void aHiddenDomainKgAndAMissingOneTakeTheSameTimeToRefuseARouteChange() throws Exception {
        world();
        String hidden = "hidden" + RUN.toLowerCase(java.util.Locale.ROOT);
        F.kg(hidden, "Hidden KG", closed, "https://ns.test.example/hidden");                    // in Closed: Rita cannot see it
        HttpClient http = HttpClient.newHttpClient();
        String body = "{\"routes\":[],\"reason\":\"probe\"}";
        String auth = F.bearer("rita");
        for (String ghost : List.of("ghost" + RUN.toLowerCase(java.util.Locale.ROOT), "Not A Slug!")) {
            HttpRequest h = routesPut(hidden, auth, body), g = routesPut(ghost, auth, body);
            sameTime("hidden vs missing Domain KG (" + ghost + ")", http, h, g, 404);
        }
    }

    HttpRequest routesPut(String slug, String auth, String body) {
        URI uri = URI.create("http://localhost:" + port + "/api/v1/graph/kgs/" + java.net.URLEncoder.encode(slug, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20") + "/routes");
        return HttpRequest.newBuilder(uri).header("Authorization", auth).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    /** Per side, after the warm-up: enough for K-S at α = 0.01 to see a real difference on a loaded machine. */
    static final int TIMED = 600, WARM_UP = 50;
    /** The effect bound: a K-S distance under this is no usable signal, however small p gets with this many samples. */
    static final double MAX_D = 0.1;

    /**
     * Times the two queries alternately (one pooled sample of {@link #TIMED} a side, the order swapped each round) and fails only when the
     * latencies differ both significantly (K-S p at most 0.01) and by enough to use (K-S D at least {@link #MAX_D}): with this many samples
     * a busy machine's drift alone can make p small, but not D large.
     */
    static void sameTime(String what, HttpClient http, URI uri, String auth, String qHidden, String qGhost, int expected) throws Exception {
        sameTime(what, http, postTo(uri, auth, qHidden), postTo(uri, auth, qGhost), expected);
    }

    static HttpRequest postTo(URI uri, String auth, String body) {
        return HttpRequest.newBuilder(uri).header("Authorization", auth).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    /** {@link #sameTime(String, HttpClient, URI, String, String, String, int)} for any two requests (the same method on two paths). */
    static void sameTime(String what, HttpClient http, HttpRequest qHidden, HttpRequest qGhost, int expected) throws Exception {
        double[] h = new double[TIMED], g = new double[TIMED];
        for (int i = -WARM_UP; i < TIMED; i++) {
            boolean hiddenFirst = (i & 1) == 0;
            long a = time(http, hiddenFirst ? qHidden : qGhost, expected);
            long b = time(http, hiddenFirst ? qGhost : qHidden, expected);
            if (i >= 0) {
                h[i] = hiddenFirst ? a : b;
                g[i] = hiddenFirst ? b : a;
            }
        }
        double d = ksD(h, g), p = ksPValue(h, g);
        double[] hs = h.clone(), gs = g.clone();
        Arrays.sort(hs);
        Arrays.sort(gs);
        String summary = "K-S " + what + ": n = " + TIMED + " a side, D = " + d + ", p = " + p + ", medians " + hs[TIMED / 2] / 1e3 + " µs and "
                + gs[TIMED / 2] / 1e3 + " µs";
        System.out.println(summary);
        assertTrue(p > 0.01 || d < MAX_D, "the two can be told apart by time: " + summary);
    }

    static long time(HttpClient http, URI uri, String auth, String body) throws Exception {
        return time(http, uri, auth, body, 200);
    }

    static long time(HttpClient http, URI uri, String auth, String body, int expected) throws Exception {
        return time(http, postTo(uri, auth, body), expected);
    }

    static long time(HttpClient http, HttpRequest req, int expected) throws Exception {
        long t = System.nanoTime();
        HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
        long d = System.nanoTime() - t;
        if (r.statusCode() != expected || r.body().contains("\"value\"")) {
            throw new AssertionError("a probe query answered " + r.statusCode() + " " + r.body());
        }
        return d;
    }

    /** The two-sample Kolmogorov-Smirnov statistic D: the largest gap between the two empirical distributions. */
    static double ksD(double[] x, double[] y) {
        double[] a = x.clone(), b = y.clone();
        Arrays.sort(a);
        Arrays.sort(b);
        int i = 0, j = 0;
        double d = 0;
        while (i < a.length && j < b.length) {
            double v = Math.min(a[i], b[j]);
            while (i < a.length && a[i] <= v) {
                i++;
            }
            while (j < b.length && b[j] <= v) {
                j++;
            }
            d = Math.max(d, Math.abs((double) i / a.length - (double) j / b.length));
        }
        return d;
    }

    /** The two-sample Kolmogorov-Smirnov test's p-value (the asymptotic distribution, with Stephens' correction). */
    static double ksPValue(double[] x, double[] y) {
        double d = ksD(x, y);
        double en = Math.sqrt((double) x.length * y.length / (x.length + y.length));
        double lambda = (en + 0.12 + 0.11 / en) * d;
        double sum = 0;
        for (int k = 1; k <= 100; k++) {
            sum += (k % 2 == 1 ? 2 : -2) * Math.exp(-2.0 * k * k * lambda * lambda);
        }
        return Math.max(0, Math.min(1, sum));
    }

    static Set<String> graphs(JsonNode answer) {
        Set<String> out = new java.util.HashSet<>();
        answer.path("results").path("bindings").forEach(b -> out.add(b.path("g").path("value").asText()));
        return out;
    }
}
