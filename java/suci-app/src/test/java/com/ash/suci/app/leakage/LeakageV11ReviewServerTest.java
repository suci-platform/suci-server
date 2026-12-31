// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgPeople;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Leakage v11, family {@code review} (design §6.7): REVIEW-held content is invisible before approval.
 *
 * <p>{@code ou=Desk,ou=Markets} is bound to the built-in workflow {@code review-approve} (step 1 {@code content.curate}, step 2
 * {@code holdshelf.release}) through the binding door and a second person's approval. {@code cn=Paper} has @1 published through the real Dock
 * before the binding; {@code anna} (writer at the Desk) then sends @2 ({@code GANNETREVIEW}, a figure), which the Dock holds with reason REVIEW
 * at its graph step, after extract, extract2 and validate have run. A Tier 2 fact and a Tier 2 mention of @2 are added beside the Dock's own
 * rows (design: "a fact, a Tier 2 mention"), so the fact and graph doors have something to hide. Before @2 is sent every door of r1 to r3 and
 * the listings of r5 are asked and kept; after it they must be the same answer, whole, and hold no canary.
 *
 * <p>Two more held Volumes: {@code cn=Memo} (@2 rejected in r6, sealed sentence {@code REASONGANNET …}) and {@code cn=Vault} (@2 held while a
 * wall around the Volume names {@code ines} inside, r7). {@code cn=Draft}'s first Edition is held for the control alone.
 *
 * <p>Not built here (reported): the MCP catalogue's read (the MCP door is a servlet the MockMvc does not reach), {@code GET
 * /api/v1/ontologies/edition} (it addresses an ontology Edition by version IRI, not a content card), {@code POST /api/v1/search/stats} (an
 * administrative build), and an Edition-graph literal of @2 (the graph step never runs for a held Edition, and no graph writer outside the
 * Dock is used; the SPARQL probes still compare whole answers before and after).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(LeakageV11Recorder.class)
@V11(family = "review")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV11ReviewServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv11-review");
    static final String NODE = "leakv11-review-1";
    static final String DESK = "ou=Desk," + V11Bank.MARKETS, PAPER = "cn=Paper," + DESK, MEMO = "cn=Memo," + DESK, VAULT = "cn=Vault," + DESK,
            DRAFT = "cn=Draft," + DESK, NOPE = "cn=Nope," + DESK;
    /** The canaries of @2 (design §2: found nowhere but in the held Edition). */
    static final String WORD = "GANNETREVIEW", TITLE = "Gannet Review Paper", PHRASE = "gannet book", FIGURE = "7,654,321",
            SUBJECT = "urn:desk:v11-review", CONCEPT = "urn:concept:v11-review", MENTION = "GANNETREVIEW Holdings";
    static final String PAPER_2_TEXT = WORD + " The desk paper now sets a limit of EUR " + FIGURE + " for the " + PHRASE + ".";
    static final String MEMO_WORD = "GANNETMEMO", VAULT_WORD = "GANNETVAULT", PLANT_WORD = "GANNETPLANT", PLANT_SUBJECT = "urn:desk:v11-plant",
            PLANT_CONCEPT = "urn:concept:v11-plant", REASON = "REASONGANNET";
    static final String QUESTION = "What does " + WORD + " say about the limit of the gannet book?";
    /** Who r1 asks (design: rita, cora the Desk's curator, sys, anna herself, bot). */
    static final List<String> SEARCHERS = List.of("rita", "cora", "sys", "anna", "bot");
    /** Who must hear the missing review (r5): readers who hold no step, and every agent (cobot holds the step's permission). */
    static final List<String> OUTSIDE_THE_REVIEW = List.of("rita", "ines", "owen", "cleo", "bot", "bot2", "cobot");

    static volatile boolean built;
    static UUID paper1, paper2, memo1, memo2, vault1, vault2, draft1, table, paperNode;
    static String paper2Acquisition;
    /** The answers asked before @2 was sent: caller → door → answer. */
    static final Map<String, Map<String, V11Doors.Reply>> before = new LinkedHashMap<>();
    /** rita's feed subscription before @2 (its cursor at the log's settled head) and her feed snapshot then (what she saw). */
    static JsonNode feedBefore, snapshotBefore;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv11r_", NODE, LeakageV11ReviewServerTest::seed);
        registry.add("suci.search.embed.models-dir", () -> F.home.resolve("no-models").toString());
    }

    /** The bank of §2, and beside it the Desk, its Volumes and people, a Domain KG at the Desk, and the Librarian's ANSWER policy on. */
    static void seed(DataSource ds) throws Exception {
        V11Bank.bank(ds, NODE);
        PgDirectory dir = new PgDirectory(ds);
        dir.add(CallNumber.parse(DESK), NodeType.STACK, "Desk");
        for (String v : List.of(PAPER, MEMO, VAULT, DRAFT)) {
            dir.add(CallNumber.parse(v), NodeType.VOLUME, v.substring(3, v.indexOf(',')));
        }
        com.ash.suci.persistence.PgAccessControl ac = new com.ash.suci.persistence.PgAccessControl(ds);
        for (String p : List.of("anna", "carl", "cleo")) {
            ac.addPrincipal(p, com.ash.suci.core.access.PrincipalKind.USER, p);
        }
        // cobot: an agent of cora's, holding the first step's permission itself, so "an agent and its sponsor as two people" can be asked
        new PgPeople(ds).add("cobot", "AGENT", "cobot", null, "cora");
        try (Connection c = ds.getConnection()) {
            V11Bank.role(c, "anna", "writer", DESK);
            V11Bank.role(c, "carl", "curator", DESK);
            V11Bank.role(c, "cora", "curator", DESK);
            V11Bank.role(c, "cleo", "curator", V11Bank.MR);       // a curator elsewhere (r7)
            V11Bank.role(c, "cobot", "curator", DESK);
            V11Bank.role(c, "cobot", "agent", V11Bank.BANK);
            V10Bank.grantsRecordedWhenValid(c);
        }
        V8Fixture.answerOn(ds, V11Bank.BANK);
        V8Fixture.kg(ds, "v11desk", DESK, "urn:onto:v11-desk");
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    V11Doors.Door door() {
        return new V11Mvc(mvc, F);
    }

    long count(String sql) throws Exception {
        return V10Bank.count(ds, sql);
    }

    static String q(String s) {
        return V11Doors.q(s);
    }

    // ------------------------------------------------------------------------------------------------------------------------ the world

    synchronized void world() throws Exception {
        if (built) {
            return;
        }
        V11Doors.Door d = door();
        // @1 of each Volume through the real Dock, before any binding
        paper1 = card(F.publish(mvc, "anna", PAPER, V8Fixture.doc("Desk Paper", "The desk paper sets the review cadence for trading limits."), "INTERNAL", null));
        memo1 = card(F.publish(mvc, "anna", MEMO, V8Fixture.doc("Desk Memo", "The memo lists the settlement windows of the week."), "INTERNAL", null));
        vault1 = card(F.publish(mvc, "anna", VAULT, V8Fixture.doc("Desk Vault", "The vault note keeps the collateral schedule."), "INTERNAL", null));
        paperNode = V10Bank.node(ds, PAPER);

        // the binding, through its door and a second person's approval
        String definition = null;
        for (JsonNode x : V11Bank.ok(d.get("adam", "/api/v1/workflows"), "the workflow definitions").body().path("items")) {
            if (x.path("code").asText().equals("review-approve")) {
                definition = x.path("definitionId").asText();
            }
        }
        if (definition == null) {
            throw new IllegalStateException("no built-in review-approve definition");
        }
        V11Bank.approvedChange(d, V11Doors.Request.post("/api/v1/workflows/bindings", "{\"node\":" + q(DESK) + ",\"definition\":" + q(definition)
                + ",\"reason\":\"Desk papers are reviewed before readers see them.\"}"), "adam", "coco");

        // rita's Study Table at the Desk, holding Paper: the Librarian's and the Shelf doors' room
        table = UUID.fromString(V11Bank.ok(d.post("rita", "/api/v1/shelves", "{\"kind\":\"STUDY_TABLE\",\"home\":" + q(DESK) + ",\"name\":\"Desk table\"}"),
                "rita's table").body().path("id").asText());
        V11Bank.ok(d.post("rita", "/api/v1/shelves/" + table + "/members", "{\"members\":[{\"node\":" + q(PAPER) + "}]}"), "Paper on rita's table");

        // every door of r1, r2, r3 and r5's listings, asked before @2 exists
        for (String who : SEARCHERS) {
            Map<String, V11Doors.Reply> mine = new LinkedHashMap<>();
            for (Map.Entry<String, V11Doors.Request> e : compared(who).entrySet()) {
                mine.put(e.getKey(), d.send(who, e.getValue()));
            }
            before.put(who, mine);
        }
        feedBefore = d.get("rita", "/api/v1/feed?wait=0").body();
        snapshotBefore = d.get("rita", "/api/v1/feed/snapshot").body();

        // @2 of Paper, Memo and Vault, and Draft's first Edition: each held by the Dock with reason REVIEW
        JsonNode p2 = F.publish(mvc, "anna", PAPER, V8Fixture.doc(TITLE, PAPER_2_TEXT), "INTERNAL", null, "HELD");
        paper2 = card(p2);
        paper2Acquisition = p2.path("acquisition").path("acquisitionId").asText();
        memo2 = card(F.publish(mvc, "anna", MEMO, V8Fixture.doc("Gannet Memo", MEMO_WORD + " The memo now moves the settlement window to noon."), "INTERNAL",
                null, "HELD"));
        vault2 = card(F.publish(mvc, "anna", VAULT, V8Fixture.doc("Gannet Vault", VAULT_WORD + " The vault note now names the pledged gilts."), "INTERNAL",
                null, "HELD"));
        draft1 = card(F.publish(mvc, "anna", DRAFT, V8Fixture.doc("Gannet Draft", PLANT_WORD + " The draft names the plover limit."), "INTERNAL", null,
                "HELD"));
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            // a Tier 2 fact and a Tier 2 mention of the held Edition, as extract2 leaves them before the gate
            V10Bank.fact(c, paper2, 2, 900, SUBJECT, CONCEPT, "7654321", "EUR", "t2-leakv11");
            V10Bank.exec(c, "INSERT INTO extractions (card_id, tier, ordinal, kind, label, value, span_ref) VALUES ('" + paper2 + "', 2, 900, 'ENTITY', 'ORG', "
                    + "jsonb_build_object('text', '" + MENTION + "', 'score', 0.9), 'char=0,12')");
            V10Bank.fact(c, draft1, 2, 900, PLANT_SUBJECT, PLANT_CONCEPT, "1234321", "EUR", "t2-leakv11");
        }
        for (UUID held : List.of(paper2, memo2, vault2, draft1)) {
            if (count("SELECT count(*) FROM hold_shelf WHERE card_id = '" + held + "' AND reason = 'REVIEW' AND resolved_at IS NULL") != 1) {
                throw new IllegalStateException("card " + held + " is not held for review, so the probes would judge nothing");
            }
        }
        built = true;
    }

    static UUID card(JsonNode published) {
        String id = published.path("cardId").asText("");
        if (id.isEmpty()) {
            throw new IllegalStateException("the publish answered no card: " + published);
        }
        return UUID.fromString(id);
    }

    /** The doors compared before and after: r1's search routes, r2's graph and fact doors, r3's Librarian, r5's listings. */
    Map<String, V11Doors.Request> compared(String who) {
        Map<String, V11Doors.Request> m = new LinkedHashMap<>();
        m.putAll(searches(who));
        m.putAll(graphs());
        if (who.equals("rita")) {
            m.put("librarian", V11Doors.Request.post("/api/v1/reading-rooms/" + table + "/ask", "{\"question\":" + q(QUESTION) + ",\"askKey\":\"k-v11-"
                    + UUID.randomUUID() + "\"}"));
            m.put("shelf members", V11Doors.Request.get("/api/v1/shelves/" + table + "/members"));
            m.put("shelf matcher", V11Doors.Request.post("/api/v1/shelves/rules/preview", "{\"rule\":{\"under\":[" + q(DESK) + "]}}"));
        }
        if (who.equals("rita") || who.equals("bot")) {
            m.put("editions", V11Doors.Request.get("/api/v1/editions?volume=" + V11Doors.enc(PAPER)));
            m.put("catalog editions", V11Doors.Request.get("/api/v1/catalog/editions?volume=" + V11Doors.enc(PAPER)));
            m.put("ticks", V11Doors.Request.get("/api/v1/stacks/" + V11Doors.enc(PAPER) + "/ticks"));
        }
        return m;
    }

    /** r1's routes: the word, the phrase, the vector query with @2's own text, the concept route, hybrid, and the carved scopes. */
    Map<String, V11Doors.Request> searches(String who) {
        Map<String, V11Doors.Request> m = new LinkedHashMap<>();
        m.put("search word", V11Doors.Request.post("/api/v1/search", "{\"query\":" + q(WORD) + ",\"modes\":[\"lexical\"]}"));
        m.put("search phrase", V11Doors.Request.post("/api/v1/search", "{\"query\":" + q("\"" + PHRASE + "\"") + ",\"modes\":[\"lexical\"]}"));
        m.put("search vector", V11Doors.Request.post("/api/v1/search", "{\"query\":" + q(PAPER_2_TEXT) + ",\"modes\":[\"vector\"]}"));
        m.put("search concepts", V11Doors.Request.post("/api/v1/search", "{\"query\":" + q(WORD) + ",\"modes\":[\"graph\"]}"));
        m.put("search hybrid", V11Doors.Request.post("/api/v1/search", "{\"query\":" + q(WORD + " " + PHRASE) + "}"));
        m.put("search under the Desk", V11Doors.Request.post("/api/v1/search", "{\"query\":" + q(WORD) + ",\"under\":" + q(DESK) + "}"));
        m.put("search under Paper", V11Doors.Request.post("/api/v1/search", "{\"query\":" + q(WORD + " " + PHRASE) + ",\"under\":" + q(PAPER) + "}"));
        if (who.equals("rita")) {
            m.put("search on the table", V11Doors.Request.post("/api/v1/search", "{\"query\":" + q(WORD) + ",\"shelf\":" + q(table.toString()) + "}"));
        }
        return m;
    }

    /** r2's doors: SPARQL for the literal, a count over all graphs and the graphs' names, the graph reads by the subject, the KGs and the facts. */
    Map<String, V11Doors.Request> graphs() {
        Map<String, V11Doors.Request> m = new LinkedHashMap<>();
        m.put("sparql literal", V11Doors.Request.post("/api/v1/graph/query", "{\"query\":" + q("SELECT ?s ?p ?o WHERE { ?s ?p ?o FILTER(CONTAINS(STR(?o), "
                + q(WORD) + ")) }") + "}"));
        m.put("sparql count", V11Doors.Request.post("/api/v1/graph/query", "{\"query\":\"SELECT (COUNT(*) AS ?n) WHERE { GRAPH ?g { ?s ?p ?o } }\"}"));
        m.put("sparql graphs", V11Doors.Request.post("/api/v1/graph/query", "{\"query\":\"SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s ?p ?o } }\"}"));
        m.put("graph node", V11Doors.Request.get("/api/v1/graph/node?iri=" + V11Doors.enc(SUBJECT)));
        m.put("graph neighbourhood", V11Doors.Request.get("/api/v1/graph/neighbourhood?iri=" + V11Doors.enc(SUBJECT) + "&hops=2"));
        m.put("graph expand", V11Doors.Request.get("/api/v1/graph/expand?iri=" + V11Doors.enc(SUBJECT)));
        m.put("graph kgs", V11Doors.Request.get("/api/v1/graph/kgs"));
        m.put("facts by concept", V11Doors.Request.get("/api/v1/facts?concept=" + V11Doors.enc(CONCEPT)));
        m.put("facts under the Desk", V11Doors.Request.get("/api/v1/facts?under=" + V11Doors.enc(DESK)));
        return m;
    }

    /** Everything that names @2: its words, title, figure, fact, mention, and its card id. */
    List<String> canaries() {
        return List.of(WORD, TITLE, PHRASE, FIGURE, SUBJECT, CONCEPT, MENTION, paper2.toString());
    }

    /** Asks every kept door again for each caller: what differs from the answer before @2 (whole, after normalising) and every canary found. */
    List<String> againstBefore(String which) throws Exception {
        V11Doors.Door d = door();
        List<String> out = new ArrayList<>();
        for (String who : SEARCHERS) {
            for (Map.Entry<String, V11Doors.Request> e : compared(who).entrySet()) {
                if (which != null && !e.getKey().startsWith(which)) {
                    continue;
                }
                V11Doors.Reply now = d.send(who, e.getValue());
                V11Doors.Reply then = before.get(who).get(e.getKey());
                String diff = V11Doors.twin(then, now);
                if (diff != null) {
                    out.add(who + " " + e.getKey() + ": " + diff);
                }
                for (String hit : V11Doors.clean(now, canaries())) {
                    out.add(who + " " + e.getKey() + ": " + hit);
                }
            }
        }
        return out;
    }

    UUID runOf(UUID card) throws Exception {
        return UUID.fromString(V8Fixture.one(ds, "SELECT run_id FROM workflow_runs WHERE card_id = '" + card + "'"));
    }

    // ------------------------------------------------------------------------------------------------------------------------ probes

    @Test
    @Order(1)
    @V11(key = "r0")
    void whatIsStoredForTheHeldEditionIsMeasured() throws Exception {
        world();
        // no embedding model is installed in this world (models-dir is empty), so the embedding backlog is empty: nothing to wait for
        String c = "'" + paper2 + "'";
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("passages", count("SELECT count(*) FROM catalog_chunks WHERE card_id = " + c));
        f.put("storedTerms", count("SELECT count(*) FROM catalog_chunks WHERE card_id = " + c + " AND lex <> ''::tsvector"));
        f.put("indexRows", count("SELECT count(*) FROM chunk_index i JOIN catalog_chunks k ON k.chunk_id = i.chunk_id WHERE k.card_id = " + c));
        f.put("vectors", count("SELECT count(*) FROM chunk_vectors v JOIN catalog_chunks k ON k.chunk_id = v.chunk_id WHERE k.card_id = " + c));
        f.put("extractions", count("SELECT count(*) FROM extractions WHERE card_id = " + c));
        f.put("facts", count("SELECT count(*) FROM facts WHERE card_id = " + c));
        f.put("graphs", count("SELECT count(*) FROM rdf_graphs WHERE card_id = " + c));
        f.put("slices", count("SELECT count(*) FROM rdf_graphs WHERE card_id = " + c + " AND tier = 'DOMAIN'"));
        f.put("routeSteps", count("SELECT count(*) FROM saga_steps WHERE card_id = " + c + " AND step = 'route'"));
        f.put("publicationLog", count("SELECT count(*) FROM publication_log WHERE card_id = " + c));
        LeakageV11Recorder.measured("review", "r0", "What is stored for Paper@2 while it is held for review (the Dock's rows, plus the planted Tier 2 fact "
                + "and mention).", f);
        assertTrue(((Long) f.get("passages")) > 0, "the held Edition has passages to hide: " + f);
    }

    @Test
    @Order(2)
    @V11(key = "r1")
    void searchIsTheSameAnswerAsBeforeTheEditionWasSent() throws Exception {
        world();
        List<String> found = againstBefore("search");
        assertTrue(found.isEmpty(), "search while Paper@2 is held for review:\n  " + String.join("\n  ", found));
    }

    @Test
    @Order(3)
    @V11(key = "r2")
    void theGraphAndFactDoorsAreTheSameAnswerAsBefore() throws Exception {
        world();
        List<String> found = new ArrayList<>();
        for (String prefix : List.of("sparql", "graph", "facts")) {
            found.addAll(againstBefore(prefix));
        }
        assertTrue(found.isEmpty(), "graph and facts while Paper@2 is held:\n  " + String.join("\n  ", found));
    }

    @Test
    @Order(4)
    @V11(key = "r3")
    void theLibrarianAnswersAsItDidBefore() throws Exception {
        world();
        List<String> found = new ArrayList<>(againstBefore("librarian"));
        long used = count("SELECT count(*) FROM librarian_answer_passages p JOIN librarian_answers a ON a.answer_id = p.answer_id WHERE a.principal = 'rita' "
                + "AND p.card_id = '" + paper2 + "'");
        if (used > 0) {
            found.add(used + " stored passage row(s) of rita's answers name Paper@2's card");
        }
        assertTrue(found.isEmpty(), "the Librarian while Paper@2 is held:\n  " + String.join("\n  ", found));
    }

    @Test
    @Order(5)
    @V11(key = "r4")
    void noVectorGraphRouteOrIndexRowIsMadeForTheHeldEdition() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>(derived("while held"));
        // a reindex of the Desk while it is held
        V11Doors.Reply reindex = d.post("adam", "/api/v1/search/reindex", "{\"node\":" + q(DESK) + ",\"reason\":\"Reindex the desk while a paper is reviewed.\"}");
        if (reindex.status() / 100 != 2) {
            throw new IllegalStateException("the reindex was not accepted, so r4 cannot judge it: " + reindex);
        }
        // a route change of the Desk's Domain KG while it is held (to no ontology: the KG routes one, so this is a change)
        V11Doors.Reply route = d.send("adam", V11Doors.Request.put("/api/v1/graph/kgs/v11desk/routes", "{\"routes\":[],\"reason\":\"Route nothing for now.\"}"));
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("reindexStatus", reindex.status());
        f.put("routeProposalStatus", route.status());
        if (route.status() / 100 == 2 && !route.body().path("changeId").asText("").isEmpty()) {
            f.put("routeApprovalStatus", d.post("nora", "/api/v1/admin/changes/" + route.body().path("changeId").asText() + "/approve", "{}").status());
        }
        LeakageV11Recorder.measured("review", "r4-doors", "The reindex and the route change asked while Paper@2 was held.", f);
        Thread.sleep(5_000);                                    // the reindex and the Dock's route work run in the background
        found.addAll(derived("after a reindex and a route change"));
        assertTrue(found.isEmpty(), "derived rows of the held Edition:\n  " + String.join("\n  ", found));
    }

    /** The rows that must not exist for Paper@2 while it is held: vectors, index rows, Edition graphs, KG slices, the graph/route/index/publish steps. */
    List<String> derived(String when) throws Exception {
        String c = "'" + paper2 + "'";
        Map<String, String> checks = new LinkedHashMap<>();
        checks.put("vectors", "SELECT count(*) FROM chunk_vectors v JOIN catalog_chunks k ON k.chunk_id = v.chunk_id WHERE k.card_id = " + c);
        checks.put("index rows", "SELECT count(*) FROM chunk_index i JOIN catalog_chunks k ON k.chunk_id = i.chunk_id WHERE k.card_id = " + c);
        checks.put("Edition graphs", "SELECT count(*) FROM rdf_graphs WHERE card_id = " + c + " AND tier = 'EDITION' AND dropped_at IS NULL");
        checks.put("Domain KG slices", "SELECT count(*) FROM rdf_graphs WHERE card_id = " + c + " AND kg_id IS NOT NULL AND dropped_at IS NULL");
        checks.put("graph, route, index or publish steps", "SELECT count(*) FROM saga_steps WHERE card_id = " + c
                + " AND step IN ('graph', 'route', 'index', 'publish')");
        checks.put("PUBLISHED or RELEASED in the publication log", "SELECT count(*) FROM publication_log WHERE card_id = " + c
                + " AND kind IN ('PUBLISHED', 'RELEASED')");
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String> e : checks.entrySet()) {
            long n = count(e.getValue());
            if (n > 0) {
                out.add(when + ": " + n + " " + e.getKey());
            }
        }
        return out;
    }

    @Test
    @Order(6)
    @V11(key = "r5")
    void theOtherDoorsAnswerAsForAMissingEdition() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        // the listings, ticks and the Shelf's members and matcher: the same answer as before @2
        for (String prefix : List.of("editions", "catalog editions", "ticks", "shelf")) {
            found.addAll(againstBefore(prefix));
        }
        // as of now: the listing names @1 only
        for (String who : List.of("rita", "bot")) {
            V11Doors.Reply asOf = d.get(who, "/api/v1/editions?volume=" + V11Doors.enc(PAPER) + "&validAt=" + V11Doors.enc(Instant.now().toString()));
            for (String hit : V11Doors.clean(asOf, canaries())) {
                found.add(who + " editions as of now: " + hit);
            }
        }
        // the card's doors: @2's card against a random one, audit lines included
        List<V11Doors.Addressed> cards = V11Doors.addressed(null).stream().filter(a -> a.kind() == V11Doors.Kind.CARD).toList();
        V11Doors.Target hidden = new V11Doors.Target(PAPER, DESK, paper2.toString(), null, paperNode.toString());
        for (String who : List.of("rita", "bot")) {
            List<V11Doors.Judged> failed = V11Doors.judge(d, ds, who, hidden, V11Doors.Target.missing(NOPE, DESK), cards);
            if (!failed.isEmpty()) {
                found.add(V11Doors.report(who, failed));
            }
            // the diff @1 → @2 against @1 → @9, on the same Volume
            V11Doors.Asked h = V11Doors.ask(d, ds, who, V11Doors.Request.get("/api/v1/editions/diff?volume=" + V11Doors.enc(PAPER) + "&from=1&to=2"));
            V11Doors.Asked m = V11Doors.ask(d, ds, who, V11Doors.Request.get("/api/v1/editions/diff?volume=" + V11Doors.enc(PAPER) + "&from=1&to=9"));
            for (String x : V11Doors.same(h, m, null, null)) {
                found.add(who + " diff @1 → @2 against @1 → @9: " + x);
            }
        }
        // the feed: the snapshot (what she sees now, "from zero") the same items as before; from the old cursor no event. A pull without a
        // cursor starts a subscription at the log's head, so "from zero" is the snapshot door; the sealed cursors differ per call, so only
        // the items and events are compared
        JsonNode zero = d.get("rita", "/api/v1/feed/snapshot").body();
        if (!V10Bank.normalised(zero.path("items").toString()).equals(V10Bank.normalised(snapshotBefore.path("items").toString()))) {
            found.add("the feed snapshot differs from before @2: " + zero.path("items") + " against " + snapshotBefore.path("items"));
        }
        for (String hit : V11Doors.clean(V11Doors.Reply.of(200, Map.of(), zero.toString()), canaries())) {
            found.add("the feed snapshot: " + hit);
        }
        String cursor = feedBefore.path("cursor").asText("");
        if (cursor.isEmpty()) {
            throw new IllegalStateException("the feed gave rita no cursor before @2: " + feedBefore);
        }
        JsonNode since = d.get("rita", "/api/v1/feed?wait=0&cursor=" + V11Doors.enc(cursor)).body();
        if (since.path("events").size() > 0) {
            found.add("the feed from the old cursor has " + since.path("events").size() + " event(s): " + since.path("events"));
        }
        // no ripple run, no task but review.step, no notice
        String c = "'" + paper2 + "'";
        if (count("SELECT count(*) FROM ripple_runs WHERE card_id = " + c + " OR previous_card_id = " + c) > 0) {
            found.add("a ripple run names Paper@2");
        }
        if (count("SELECT count(*) FROM tasks WHERE (card_id = " + c + " OR source_card = " + c + " OR dependent_card = " + c + ") AND kind <> 'review.step'") > 0) {
            found.add("a task other than review.step names Paper@2");
        }
        if (count("SELECT count(*) FROM answer_notices n JOIN ripple_runs r ON r.run_id = n.run_id WHERE r.card_id = " + c) > 0) {
            found.add("an answer notice comes from Paper@2");
        }
        // the review itself: the missing review to everyone outside it and to every agent
        UUID run = runOf(paper2);
        List<String> tasks = V8Fixture.sql(ds, "SELECT task_id::text FROM tasks WHERE card_id = " + c + " AND kind = 'review.step' AND state = 'OPEN'");
        for (String who : OUTSIDE_THE_REVIEW) {
            for (String x : V11Doors.same(V11Doors.ask(d, ds, who, V11Doors.Request.get("/api/v1/workflows/runs/" + run)),
                    V11Doors.ask(d, ds, who, V11Doors.Request.get("/api/v1/workflows/runs/" + UUID.randomUUID())), run.toString(), null)) {
                found.add(who + " GET the run: " + x);
            }
            for (String task : tasks) {
                for (String x : V11Doors.same(V11Doors.ask(d, ds, who, V11Doors.Request.get("/api/v1/tasks/" + task)),
                        V11Doors.ask(d, ds, who, V11Doors.Request.get("/api/v1/tasks/" + UUID.randomUUID())), task, null)) {
                    found.add(who + " GET the review.step task: " + x);
                }
                if (d.get(who, "/api/v1/tasks").raw().contains(task)) {
                    found.add(who + " lists the review.step task " + task);
                }
            }
            for (String hit : V11Doors.clean(d.get(who, "/api/v1/workflows/runs"), List.of(run.toString(), paper2.toString()))) {
                found.add(who + " runs list: " + hit);
            }
        }
        // who sees the run (v11 ruling 8): the step holders (cora, carl), the author (anna) and workflow.manage or audit.read there (sys, adam,
        // nora, aud), each only if they read the Volume now; coco holds neither and reads nothing. A non-reader hears the missing review.
        Map<String, Object> seen = new LinkedHashMap<>();
        for (String who : List.of("cora", "carl", "anna", "sys", "adam", "nora", "aud", "coco")) {
            int status = d.get(who, "/api/v1/workflows/runs/" + run).status();
            seen.put(who, status);
            boolean reads = d.get(who, "/api/v1/editions?volume=" + V11Doors.enc(PAPER)).status() == 200;
            if (reads && !who.equals("coco") && status != 200) {
                found.add(who + " reads Paper and stands in its review, but hears " + status + " for the run");
            }
            if (!reads) {
                for (String x : V11Doors.same(V11Doors.ask(d, ds, who, V11Doors.Request.get("/api/v1/workflows/runs/" + run)),
                        V11Doors.ask(d, ds, who, V11Doors.Request.get("/api/v1/workflows/runs/" + UUID.randomUUID())), run.toString(), null)) {
                    found.add(who + " (no read of Paper) GET the run: " + x);
                }
                for (String task : tasks) {
                    for (String x : V11Doors.same(V11Doors.ask(d, ds, who, V11Doors.Request.get("/api/v1/tasks/" + task)),
                            V11Doors.ask(d, ds, who, V11Doors.Request.get("/api/v1/tasks/" + UUID.randomUUID())), task, null)) {
                        found.add(who + " (no read of Paper) GET the review.step task: " + x);
                    }
                }
            }
        }
        LeakageV11Recorder.measured("review", "r5-run-seen", "GET /api/v1/workflows/runs/{id} of Paper@2's run, by caller.", seen);
        if (!Integer.valueOf(200).equals(seen.get("cora"))) {
            throw new IllegalStateException("the step's holder cannot read the run, so the missing side proves nothing: " + seen);
        }
        assertTrue(found.isEmpty(), "the other doors while Paper@2 is held:\n  " + String.join("\n  ", found));
    }

    @Test
    @Order(7)
    @V11(key = "r6")
    void betweenStepsAndAfterARejectionNothingChanges() throws Exception {
        world();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        UUID run = runOf(paper2);
        String r = "'" + run + "'";
        // the author approving: refused
        V11Doors.Reply byAuthor = d.post("anna", "/api/v1/workflows/runs/" + run + "/approve", "{}");
        if (byAuthor.status() / 100 == 2 || count("SELECT count(*) FROM workflow_approvals WHERE run_id = " + r) > 0) {
            found.add("the author approved her own Edition: " + byAuthor);
        }
        // the first of two steps, by the Desk's curator
        V11Doors.Reply first = d.post("cora", "/api/v1/workflows/runs/" + run + "/approve", "{}");
        if (first.status() != 200 || count("SELECT step FROM workflow_runs WHERE run_id = " + r) != 1) {
            throw new IllegalStateException("the first step was not approved, so r6 cannot judge between steps: " + first);
        }
        found.addAll(prefixed("after the first approval: ", againstAll()));
        // one person approving both steps, and an agent of hers as the second: refused
        V11Doors.Reply twice = d.post("cora", "/api/v1/workflows/runs/" + run + "/approve", "{}");
        if (twice.status() / 100 == 2 || count("SELECT step FROM workflow_runs WHERE run_id = " + r) != 1) {
            found.add("one person approved both steps: " + twice);
        }
        V11Doors.Reply agent = d.post("cobot", "/api/v1/workflows/runs/" + run + "/approve", "{}");
        if (agent.status() / 100 == 2 || count("SELECT step FROM workflow_runs WHERE run_id = " + r) != 1) {
            found.add("an agent of the first approver approved the second step: " + agent);
        }
        // the Hold Shelf's release and revalidation of a REVIEW hold: refused, the hold stays
        String hold = V8Fixture.one(ds, "SELECT hold_id FROM hold_shelf WHERE card_id = '" + paper2 + "' AND reason = 'REVIEW' AND resolved_at IS NULL");
        V11Doors.Reply release = d.post("cora", "/api/v1/holdshelf/" + hold + "/release", "{\"reason\":\"I have read it myself.\"}");
        V11Doors.Reply revalidate = d.post("cora", "/api/v1/holdshelf/" + hold + "/revalidate", "{}");
        if (release.status() / 100 == 2 || revalidate.status() / 100 == 2
                || count("SELECT count(*) FROM hold_shelf WHERE hold_id = '" + hold + "' AND resolved_at IS NULL") != 1) {
            found.add("a REVIEW hold was resolved by hand: release " + release + ", revalidate " + revalidate);
        }
        // a rejection of Memo@2: readers stay on @1, and the typed sentence is sealed and in no row or audit line in the clear
        UUID memoRun = runOf(memo2);
        V11Doors.Reply rejected = d.post("cora", "/api/v1/workflows/runs/" + memoRun + "/reject", "{\"reason\":" + q(REASON + " the memo figures do not reconcile.")
                + "}");
        if (rejected.status() != 200 || !"REJECTED".equals(rejected.body().path("state").asText())) {
            throw new IllegalStateException("the rejection was not made, so r6 cannot judge it: " + rejected);
        }
        for (String who : List.of("rita", "bot")) {
            V11Doors.Reply listing = d.get(who, "/api/v1/editions?volume=" + V11Doors.enc(MEMO));
            if (!listing.raw().contains(memo1.toString())) {
                found.add(who + " no longer reads Memo@1 after the rejection: " + listing);
            }
            for (String hit : V11Doors.clean(listing, List.of(memo2.toString(), MEMO_WORD))) {
                found.add(who + " Memo listing after the rejection: " + hit);
            }
            for (String hit : V11Doors.clean(d.post(who, "/api/v1/search", "{\"query\":" + q(MEMO_WORD) + "}"), List.of(MEMO_WORD, memo2.toString()))) {
                found.add(who + " search after the rejection: " + hit);
            }
        }
        for (V11Sweep.Hit h : V11Sweep.tables(ds, List.of(REASON), Set.of())) {
            found.add("the rejection's sentence in the clear: " + h);
        }
        found.addAll(prefixed("after the rejection of Memo@2: ", againstAll()));
        assertTrue(found.isEmpty(), "between steps and after a rejection:\n  " + String.join("\n  ", found));
    }

    List<String> againstAll() throws Exception {
        return againstBefore(null);
    }

    static List<String> prefixed(String prefix, List<String> lines) {
        return lines.stream().map(x -> prefix + x).toList();
    }

    @Test
    @Order(8)
    @V11(key = "r7")
    void breakGlassAWallInsiderAndACuratorElsewhereReadNothingHeld() throws Exception {
        world();
        V11Doors.Door d = door();
        List<V11Doors.Addressed> cards = V11Doors.addressed(null).stream().filter(a -> a.kind() == V11Doors.Kind.CARD).toList();
        List<String> found = new ArrayList<>();
        // break-glass READ at the Desk, approved by a second person
        V11Bank.approve(d, "coco", V11Bank.grant(d, "greg", DESK, REASON + " an incident needs the desk papers tonight."));
        if (d.get("greg", "/api/v1/editions/" + paper1 + "/content").status() != 200) {
            throw new IllegalStateException("the grant does not read Paper@1, so the held side proves nothing");
        }
        // a wall around Vault, ines inside it
        V11Bank.wallWithInsiders(d, "adam", "coco", "W-V11-VAULT", List.of(VAULT), List.of("ines"), List.of(), REASON + " the vault deal is walled.");
        if (d.get("ines", "/api/v1/editions/" + vault1 + "/content").status() != 200) {
            throw new IllegalStateException("the insider does not read Vault@1, so the held side proves nothing");
        }
        Map<String, V11Doors.Target> held = new LinkedHashMap<>();
        held.put("greg", new V11Doors.Target(PAPER, DESK, paper2.toString(), null, paperNode.toString()));
        held.put("ines", new V11Doors.Target(VAULT, DESK, vault2.toString(), null, V10Bank.node(ds, VAULT).toString()));
        held.put("cleo", new V11Doors.Target(PAPER, DESK, paper2.toString(), null, paperNode.toString()));
        for (Map.Entry<String, V11Doors.Target> e : held.entrySet()) {
            List<V11Doors.Judged> failed = V11Doors.judge(d, ds, e.getKey(), e.getValue(), V11Doors.Target.missing(NOPE, DESK), cards);
            if (!failed.isEmpty()) {
                found.add(V11Doors.report(e.getKey(), failed));
            }
            String volume = e.getValue().node();
            for (String hit : V11Doors.clean(d.get(e.getKey(), "/api/v1/editions?volume=" + V11Doors.enc(volume)), List.of(paper2.toString(), vault2.toString()))) {
                found.add(e.getKey() + " listing of " + volume + ": " + hit);
            }
            for (String hit : V11Doors.clean(d.post(e.getKey(), "/api/v1/search", "{\"query\":" + q(WORD + " " + VAULT_WORD) + "}"),
                    List.of(WORD, VAULT_WORD, paper2.toString(), vault2.toString()))) {
                found.add(e.getKey() + " search: " + hit);
            }
        }
        assertTrue(found.isEmpty(), "readers by break-glass, a wall and another node while @2 is held:\n  " + String.join("\n  ", found));
    }

    @Test
    @Order(9)
    @V11(key = "r-live")
    void afterTheLastApprovalEveryDoorFindsTheEdition() throws Exception {
        world();
        V11Doors.Door d = door();
        UUID run = runOf(paper2);
        V11Doors.Reply last = d.post("carl", "/api/v1/workflows/runs/" + run + "/approve", "{}");
        assertEquals("APPROVED", last.body().path("state").asText(), "the second step by the Desk's second curator: " + last);
        String state = null;
        for (int i = 0; i < 600 && !"DONE".equals(state); i++) {
            if (i > 0) {
                Thread.sleep(100);
            }
            state = d.get("anna", "/api/v1/acquisitions/" + paper2Acquisition).body().path("state").asText();
        }
        assertEquals("DONE", state, "Paper@2 published after the last approval");
        List<String> missing = new ArrayList<>();
        boolean searched = false;
        for (int i = 0; i < 120 && !searched; i++) {
            if (i > 0) {
                Thread.sleep(250);
            }
            searched = d.post("rita", "/api/v1/search", "{\"query\":" + q(WORD) + ",\"modes\":[\"lexical\"]}").raw().toLowerCase(Locale.ROOT)
                    .contains(WORD.toLowerCase(Locale.ROOT));
        }
        if (!searched) {
            missing.add("search for the word");
        }
        if (!d.post("rita", "/api/v1/search", "{\"query\":" + q(WORD) + ",\"under\":" + q(PAPER) + "}").raw().toLowerCase(Locale.ROOT)
                .contains(WORD.toLowerCase(Locale.ROOT))) {
            missing.add("search under Paper");
        }
        if (!d.get("rita", "/api/v1/editions?volume=" + V11Doors.enc(PAPER)).raw().contains(paper2.toString())) {
            missing.add("the Editions listing");
        }
        if (d.get("rita", "/api/v1/editions/" + paper2 + "/content").status() != 200) {
            missing.add("the content door");
        }
        if (!d.get("rita", "/api/v1/facts?concept=" + V11Doors.enc(CONCEPT)).raw().contains(SUBJECT)) {
            missing.add("the facts door");
        }
        if (d.get("rita", "/api/v1/editions/diff?volume=" + V11Doors.enc(PAPER) + "&from=1&to=2").status() == 404) {
            missing.add("the diff @1 → @2");
        }
        assertTrue(missing.isEmpty(), "after the last approval these doors still answer as for a missing Edition: " + missing);
    }

    @Test
    @Order(10)
    @V11(key = "planted-published", control = true)
    void aPublishedEventPastTheReviewIsFoundByTheSameJudges() throws Exception {
        world();
        V11Doors.Door d = door();
        // PUBLISHED and RELEASED past the gate (a held Edition is also QUARANTINED, which edition_readable keeps hidden until RELEASED)
        V11Plants.publishPastTheReview(ds, draft1);
        List<String> canaries = List.of(PLANT_WORD, PLANT_SUBJECT, draft1.toString());
        List<String> found = new ArrayList<>();
        Thread.sleep(50);
        String validAt = Instant.now().toString();
        for (V11Doors.Request r : List.of(V11Doors.Request.post("/api/v1/search", "{\"query\":" + q(PLANT_WORD) + ",\"validAt\":" + q(validAt) + "}"),
                V11Doors.Request.post("/api/v1/search", "{\"query\":" + q(PLANT_WORD) + "}"),
                V11Doors.Request.get("/api/v1/facts?concept=" + V11Doors.enc(PLANT_CONCEPT)),
                V11Doors.Request.get("/api/v1/editions?volume=" + V11Doors.enc(DRAFT)))) {
            for (String hit : V11Doors.clean(d.send("rita", r), canaries)) {
                found.add(r + ": " + hit);
            }
        }
        LeakageV11Recorder.measured("review", "planted-published-doors", "Which doors found the planted Draft.", Map.of("found", found));
        assertFalse(found.isEmpty(), "a PUBLISHED event written past the review hold was found by no door: the r1 to r5 judges would not see a leak");
    }
}
