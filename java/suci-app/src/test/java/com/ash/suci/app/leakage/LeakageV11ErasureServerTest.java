// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.graph.GraphStores;
import com.ash.suci.app.records.DsarSearchJob;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditionKeys;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Leakage v11, family {@code erasure} (design §6.6): an erased Edition leaves nothing in text, vectors, derived data, the lake or the logs.
 *
 * <p>Editions published through the real Dock (sealed, in the lake): {@code cn=Curlew} @1, erased whole on a DSAR case; {@code cn=Snipe} @1, erased
 * by successor (owner decision 6: @2 without the name is published, then @1 is shredded); {@code cn=Dunlin} @1 and @2 for the refusals of
 * {@code e7}. Beside Curlew@1: a Tier 2 fact, a Librarian answer that used a passage, a Domain KG slice, and the DSAR case's hits and review
 * tasks. Before the erasure the test keeps every id, every passage hash, each passage's vectors and the lake listing.
 *
 * <p>Not built here (each would need a server path the test cannot drive without a model or another lane's machinery): a Tier 3 extraction
 * by a language model, a stored diff and a ripple task (the diff and ripple workers), a review run with a rejection note, a disposition note.
 * Their tables are still searched by {@code e2}'s sweep of every table; nothing of theirs is there to find.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith({LeakageV11Recorder.class, OutputCaptureExtension.class})
@V11(family = "erasure")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV11ErasureServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv11-erasure");
    static final String NODE = "leakv11-erasure-1";
    static final String CURLEW = "cn=Curlew," + V11Bank.MR, SNIPE = "cn=Snipe," + V11Bank.MR, DUNLIN = "cn=Dunlin," + V11Bank.MR,
            SCRATCH = "cn=Scratch," + V11Bank.MR;
    static final String WORD = "CURLEWERASE", TITLE = "Curlew Erasure Memorandum", FIGURE = "7,654,321", SUBJECT = "urn:desk:v11-erasure",
            CONCEPT = "urn:concept:v11-erasure";
    static final List<String> NAMES = List.of("Zelda Quorn", "Quorn, Zelda");
    static final String CURLEW_TEXT = WORD + " The desk named Zelda Quorn as counterparty for EUR " + FIGURE + ".\n\nSettlement " + WORD
            + " runs nightly for Zelda Quorn.";

    static String curlew1, snipe1, snipe2, dunlin1, dunlin2, caseId, answer, keyCurlew, keySnipe;
    static String erasureC, erasureS, changeC, changeS, certC, certS;
    static Instant beforeSnipe2, beforeErasure;
    static final List<Long> chunks = new ArrayList<>();
    static final List<String> hashes = new ArrayList<>(), keptIds = new ArrayList<>();
    static List<V11Sweep.Embedding> kept = List.of();
    static Map<String, String> lake0, lake1, lake2, lake3, lake4;
    static String table;
    static final Map<String, Object> built = new LinkedHashMap<>();
    static boolean world, erased;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    DsarSearchJob searchJob;
    @Autowired
    GraphStores stores;
    @Autowired
    PgEditionKeys editionKeys;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv11e_", NODE, ds -> {
            V11Bank.bank(ds, NODE);
            PgDirectory dir = new PgDirectory(ds);
            for (String v : List.of(CURLEW, SNIPE, DUNLIN, SCRATCH)) {
                dir.add(CallNumber.parse(v), NodeType.VOLUME, v.substring(3, v.indexOf(',')));
            }
        });
        try (Connection c = DriverManager.getConnection(F.admin, F.user, F.pw); Statement st = c.createStatement()) {
            st.execute("ALTER DATABASE " + F.name + " SET log_parameter_max_length = 0");
        }
        registry.add("suci.search.embed.models-dir", () -> F.home.resolve("no-models").toString());
        registry.add("suci.dsar.search-first-seconds", () -> "86400");
        registry.add("suci.retention.sweep-first-seconds", () -> "86400");
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    V11Doors.Door door() {
        return new V11Mvc(mvc, F);
    }

    Path lakeRoot() {
        return F.home.resolve("lake");
    }

    // ------------------------------------------------------------------------------------------------------------------------ the world

    synchronized void world() throws Exception {
        if (world) {
            return;
        }
        V11Doors.Door d = door();
        JsonNode c = F.publish(mvc, "cora", CURLEW, V8Fixture.doc(TITLE, CURLEW_TEXT), "INTERNAL", null);
        curlew1 = c.path("cardId").asText();
        keyCurlew = c.path("keyId").asText();
        JsonNode s = F.publish(mvc, "cora", SNIPE, V8Fixture.doc("Snipe Counterparty Note", WORD + " Zelda Quorn holds the Snipe account."), "INTERNAL", null);
        snipe1 = s.path("cardId").asText();
        keySnipe = s.path("keyId").asText();
        beforeSnipe2 = Instant.now();
        Thread.sleep(50);
        snipe2 = F.publish(mvc, "cora", SNIPE, V8Fixture.doc("Snipe Counterparty Note", "The Snipe account is held by the desk."), "INTERNAL", null)
                .path("cardId").asText();
        dunlin1 = F.publish(mvc, "cora", DUNLIN, V8Fixture.doc("Dunlin Notes", "The Dunlin desk settles weekly."), "INTERNAL", null).path("cardId").asText();
        dunlin2 = F.publish(mvc, "cora", DUNLIN, V8Fixture.doc("Dunlin Notes", "The Dunlin desk settles every Friday."), "INTERNAL", null).path("cardId").asText();
        if (keyCurlew.isEmpty() || keySnipe.isEmpty()) {
            throw new IllegalStateException("the Dock sealed no key for the Editions to erase");
        }
        // what is read out of Curlew@1 besides its passages
        try (Connection x = ds.getConnection()) {
            x.setAutoCommit(true);
            V10Bank.fact(x, UUID.fromString(curlew1), 2, 900, SUBJECT, CONCEPT, "7654321", "EUR", "t2-leakv11");
            long ordinal;
            String sha;
            try (PreparedStatement ps = x.prepareStatement("SELECT ordinal, chunk_sha256 FROM catalog_chunks WHERE card_id = ?::uuid ORDER BY ordinal DESC LIMIT 1")) {
                ps.setString(1, curlew1);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException("Curlew@1 has no passages");
                    }
                    ordinal = rs.getLong(1);
                    sha = rs.getString(2);
                }
            }
            UUID shelf = V10Bank.shelf(x, V11Bank.MR, "cora");
            answer = V10Bank.answer(x, "cora", shelf, UUID.fromString(curlew1), (int) ordinal, sha).toString();
        }
        try {
            V8Fixture.kg(ds, "v11-erasure", V11Bank.MR, "urn:ont:v11-erasure");
            V8Fixture.slice(ds, stores, "v11-erasure", curlew1, List.<String[]>of(new String[] {SUBJECT, "urn:p:v11-counterparty", "Zelda Quorn " + WORD}));
            built.put("kgSlice", true);
        } catch (Exception e) {
            built.put("kgSlice", "not written: " + e.getClass().getSimpleName());
        }
        // what the test keeps before anything is erased: every passage id and hash, the vectors
        for (String card : List.of(curlew1, snipe1)) {
            for (String id : V8Fixture.sql(ds, "SELECT chunk_id::text FROM catalog_chunks WHERE card_id = '" + card + "'")) {
                chunks.add(Long.parseLong(id));
            }
            hashes.addAll(V8Fixture.sql(ds, "SELECT chunk_sha256 FROM catalog_chunks WHERE card_id = '" + card + "'"));
        }
        kept = V11Sweep.embeddings(ds, chunks);
        built.put("passages", chunks.size());
        built.put("vectorsKept", kept.size());
        table = V8Fixture.one(ds, "SELECT split_part(lake_snapshot_ref, '/', 1) || '/' FROM catalog_cards WHERE card_id = '" + curlew1 + "'");
        lake0 = V11Sweep.lake(lakeRoot());
        // the DSAR case that names her: its hits and review tasks are derived data of the Editions too
        V11Doors.Reply proposed = V11Bank.ok(d.post("piper", "/api/v1/dsar/cases", "{\"names\":" + V11Doors.JSON.writeValueAsString(NAMES)
                + ",\"reason\":\"An erasure request from the subject.\"}"), "proposing a case");
        caseId = proposed.body().path("caseId").asText();
        V11Bank.ok(d.get("piper2", "/api/v1/dsar/cases/" + caseId + "/subject"), "reading the names");
        V11Bank.approve(d, "piper2", proposed.body().path("changeId").asText());
        long until = System.nanoTime() + 120_000_000_000L;
        while (!"SEARCHED".equals(V8Fixture.one(ds, "SELECT state FROM dsar_cases WHERE case_id = '" + caseId + "'"))) {
            if (System.nanoTime() > until) {
                throw new IllegalStateException("the case was never searched");
            }
            searchJob.run();
            Thread.sleep(200);
        }
        keptIds.add(caseId);
        keptIds.add(answer);
        keptIds.addAll(V8Fixture.sql(ds, "SELECT hit_id::text FROM dsar_hits WHERE case_id = '" + caseId + "'"));
        keptIds.addAll(V8Fixture.sql(ds, "SELECT task_id::text FROM tasks WHERE subject_id = '" + caseId + "'"));
        built.put("dsarHits", V10Bank.count(ds, "SELECT count(*) FROM dsar_hits WHERE case_id = '" + caseId + "' AND card_id = '" + curlew1 + "'"));
        lake1 = V11Sweep.lake(lakeRoot());
        world = true;
    }

    /** The two erasures, through their doors: proposed by piper, filed by piper, approved by coco, destroyed by kim (three people). */
    synchronized void erased() throws Exception {
        world();
        if (erased) {
            return;
        }
        V11Doors.Door d = door();
        beforeErasure = Instant.now();
        erasureC = V11Bank.ok(d.post("piper", "/api/v1/erasures", "{\"basis\":\"DSAR\",\"caseId\":" + V11Doors.q(caseId) + ",\"cards\":[" + V11Doors.q(curlew1)
                + "]}"), "proposing the erasure of Curlew@1").body().path("erasureId").asText();
        erasureS = V11Bank.ok(d.post("piper", "/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(snipe1) + "]}"), "proposing the erasure of Snipe@1")
                .body().path("erasureId").asText();
        lake2 = V11Sweep.lake(lakeRoot());
        changeC = V11Bank.ok(d.post("piper", "/api/v1/erasures/" + erasureC + "/approve", "{}"), "filing Curlew's").body().path("changeId").asText();
        changeS = V11Bank.ok(d.post("piper", "/api/v1/erasures/" + erasureS + "/approve", "{}"), "filing Snipe's").body().path("changeId").asText();
        V11Bank.approve(d, "coco", changeC);
        V11Bank.approve(d, "coco", changeS);
        lake3 = V11Sweep.lake(lakeRoot());
        certC = V11Bank.ok(d.post("kim", "/api/v1/erasures/" + erasureC + "/editions/" + curlew1 + "/destroy", "{}"), "destroying Curlew@1").body()
                .path("certificateId").asText();
        certS = V11Bank.ok(d.post("kim", "/api/v1/erasures/" + erasureS + "/editions/" + snipe1 + "/destroy", "{}"), "destroying Snipe@1").body()
                .path("certificateId").asText();
        lake4 = V11Sweep.lake(lakeRoot());
        keptIds.addAll(List.of(erasureC, erasureS, changeC, changeS, certC, certS));
        erased = true;
    }

    /** Everything to search for: the words, the title, the figure, the fact's subject and concept, the subject's name forms. */
    static List<String> canaries() {
        List<String> out = new ArrayList<>(List.of(WORD, TITLE, FIGURE, SUBJECT, CONCEPT, "holds the Snipe account"));
        out.addAll(NAMES);
        return out;
    }

    /** The search routes for the erased word, the passage's own text, and as of an instant before the erasure. */
    List<V11Doors.Request> searches() throws Exception {
        String passage = CURLEW_TEXT.substring(0, CURLEW_TEXT.indexOf('\n'));
        List<V11Doors.Request> out = new ArrayList<>();
        out.add(V11Doors.Request.post("/api/v1/search", "{\"query\":" + V11Doors.q(WORD) + ",\"modes\":[\"lexical\"]}"));
        out.add(V11Doors.Request.post("/api/v1/search", "{\"query\":" + V11Doors.q("\"Zelda Quorn\"") + ",\"modes\":[\"lexical\"]}"));
        out.add(V11Doors.Request.post("/api/v1/search", "{\"query\":" + V11Doors.q(passage) + ",\"modes\":[\"vector\"]}"));
        out.add(V11Doors.Request.post("/api/v1/search", "{\"query\":" + V11Doors.q(WORD) + "}"));
        out.add(V11Doors.Request.post("/api/v1/search", "{\"query\":" + V11Doors.q(WORD) + ",\"under\":" + V11Doors.q(V11Bank.MR) + "}"));
        if (beforeErasure != null) {
            out.add(V11Doors.Request.post("/api/v1/search", "{\"query\":" + V11Doors.q(WORD) + ",\"validAt\":" + V11Doors.q(beforeErasure.toString()) + "}"));
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------------------ probes

    @Test
    @Order(1)
    @V11(key = "e-live")
    void beforeTheErasureTheSearchFindsTheEdition() throws Exception {
        world();
        V11Doors.Reply found = V11Bank.ok(door().post("cora", "/api/v1/search", "{\"query\":" + V11Doors.q(WORD) + ",\"modes\":[\"lexical\"]}"), "the search");
        V11Doors.Reply none = V11Bank.ok(door().post("cora", "/api/v1/search", "{\"query\":\"NOSUCHWORDVELEVEN\",\"modes\":[\"lexical\"]}"), "the search");
        assertTrue(found.raw().contains(curlew1) || found.raw().contains(WORD), "the curator's search finds Curlew@1 before it is erased: " + found);
        assertFalse(none.raw().contains(curlew1), "and a word nobody wrote does not");
        assertTrue(V10Bank.count(ds, "SELECT count(*) FROM catalog_chunks WHERE card_id = '" + curlew1 + "'") > 0, "its passages are stored");
        LeakageV11Recorder.measured("erasure", "e-built", "what was read out of the Editions before the erasure", built);
    }

    @Test
    @Order(2)
    @V11(key = "e1")
    void theErasedTextIsTheMissingThingAtEveryDoorAndInEverySearch() throws Exception {
        erased();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        String random = UUID.randomUUID().toString();
        for (String door : List.of("/content", "/tables", "/extracts")) {
            V11Doors.Asked h = V11Doors.ask(d, ds, "cora", V11Doors.Request.get("/api/v1/editions/" + curlew1 + door));
            V11Doors.Asked m = V11Doors.ask(d, ds, "cora", V11Doors.Request.get("/api/v1/editions/" + random + door));
            V11Doors.same(h, m, curlew1, random).forEach(x -> found.add("the curator on " + door + ": " + x));
        }
        for (V11Doors.Request r : searches()) {
            V11Doors.clean(d.send("cora", r), List.of(WORD, TITLE, curlew1, snipe1, "Zelda Quorn")).forEach(x -> found.add(r + ": " + x));
        }
        assertEquals(List.of(), found, "the erased Edition answers as a missing one and no search finds its words");
    }

    @Test
    @Order(3)
    @V11(key = "e2")
    void noTableHoldsTheErasedWordsHashesOrRowsKeyedByTheCard() throws Exception {
        erased();
        List<String> found = new ArrayList<>();
        List<String> needles = new ArrayList<>(canaries());
        needles.addAll(hashes);
        V11Sweep.tables(ds, needles, Set.of()).forEach(h -> found.add(h.toString()));
        String cards = "'" + curlew1 + "', '" + snipe1 + "'";
        for (String q : List.of("catalog_chunks WHERE card_id IN (" + cards + ")", "extractions WHERE card_id IN (" + cards + ")",
                "facts WHERE card_id IN (" + cards + ")", "llm_calls WHERE card_id IN (" + cards + ")", "rdf_graphs WHERE card_id IN (" + cards + ")",
                "edition_diffs WHERE card_a IN (" + cards + ") OR card_b IN (" + cards + ")", "dsar_hits WHERE card_id IN (" + cards + ")",
                "answer_notices WHERE answer_id = '" + answer + "'")) {
            long n = V10Bank.count(ds, "SELECT count(*) FROM " + q);
            if (n > 0) {
                found.add(n + " row(s) of " + q);
            }
        }
        found.addAll(V11Sweep.sealed(ds, List.of(UUID.fromString(curlew1), UUID.fromString(snipe1))));
        // the content hash stays on the card row by design (its signed manifest); where else it stands is recorded, not judged
        String hash = V8Fixture.one(ds, "SELECT sha256 FROM catalog_cards WHERE card_id = '" + curlew1 + "'");
        Map<String, Object> figures = new LinkedHashMap<>();
        if (hash != null && hash.matches("[0-9a-f]{64}")) {
            List<V11Sweep.Hit> at = V11Sweep.tables(ds, V11Sweep.hashForms(hash), Set.of("catalog_cards.sha256", "catalog_cards.signed_manifest"));
            figures.put("contentHashElsewhere", at.stream().map(V11Sweep.Hit::table).distinct().toList());
        }
        LeakageV11Recorder.measured("erasure", "e2-content-hash", "where the erased Edition's content hash stands besides its card row", figures);
        assertEquals(List.of(), found, "no table holds the erased words, hashes or rows keyed by the card");
    }

    @Test
    @Order(4)
    @V11(key = "e3")
    void noVectorOfTheErasedPassagesIsLeft() throws Exception {
        erased();
        List<String> found = new ArrayList<>(V11Sweep.vectors(ds, List.of(UUID.fromString(curlew1), UUID.fromString(snipe1)), chunks, kept));
        String passage = CURLEW_TEXT.substring(0, CURLEW_TEXT.indexOf('\n'));
        V11Doors.Reply r = door().post("cora", "/api/v1/search", "{\"query\":" + V11Doors.q(passage) + ",\"modes\":[\"vector\"]}");
        V11Doors.clean(r, List.of(curlew1, WORD)).forEach(x -> found.add("the vector search with the erased passage's own text: " + x));
        LeakageV11Recorder.measured("erasure", "e3-vectors", "vectors kept before the erasure to compare", Map.of("kept", kept.size()));
        assertEquals(List.of(), found, "no vector of the erased passages is left in any model");
    }

    @Test
    @Order(5)
    @V11(key = "e4")
    void theLakeIsUnchangedBySeventeenAndHoldsNoIdOrWordAndTheKeyIsGone() throws Exception {
        erased();
        List<String> found = new ArrayList<>();
        V11Sweep.changed(lake0, lake1, null).forEach(x -> found.add("the DSAR search " + x));
        V11Sweep.changed(lake1, lake2, null).forEach(x -> found.add("the proposals " + x));
        V11Sweep.changed(lake2, lake3, null).forEach(x -> found.add("the approvals " + x));
        V11Sweep.changed(lake3, lake4, table).forEach(x -> found.add("the destruction, outside the Edition's own table, " + x));
        found.addAll(V11Sweep.inTheLake(lakeRoot(), keptIds, List.of(WORD, TITLE, "Zelda Quorn")));
        // the card's own ids may stand in its sealed rows (what remains cannot be opened): recorded, not judged
        List<String> own = new ArrayList<>(List.of(curlew1, snipe1));
        LeakageV11Recorder.measured("erasure", "e4-card-ids", "files of the lake naming the erased cards' own ids",
                Map.of("files", V11Sweep.inTheLake(lakeRoot(), own, List.of()).size()));
        for (String key : List.of(keyCurlew, keySnipe)) {
            try {
                editionKeys.open(key);
                found.add("the key " + key + " still opens: what remains in the lake can be read");
            } catch (RuntimeException gone) {
                // key-gone: the wrapped bytes are wiped
            }
        }
        assertEquals(List.of(), found, "no S17 step touches the lake, the erasure only the Edition's own table, and nothing of it can be opened");
    }

    @Test
    @Order(6)
    @V11(key = "e5")
    void theServersOutputAndTheDatabaseLogHoldNoWordTitleOrName(CapturedOutput output) throws Exception {
        erased();
        List<String> found = new ArrayList<>(V11Sweep.logs(output.getAll(), canaries()));
        V11Sweep.DatabaseLog log = V11Sweep.database(ds, canaries());
        found.addAll(log.found());
        Map<String, Object> figures = new LinkedHashMap<>(log.settings());
        figures.put("logFile", log.file() == null ? "not readable" : log.file());
        LeakageV11Recorder.measured("erasure", "e5-database-log", "the database's log settings and whether its file could be read", figures);
        assertEquals(List.of(), found, "the logs hold none of the erased words, title or name forms");
    }

    @Test
    @Order(7)
    @V11(key = "e6")
    void afterTheSuccessorTheOlderEditionIsAnEditionNumberThatIsNotThere() throws Exception {
        erased();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        JsonNode list = V11Bank.ok(d.get("cora", "/api/v1/editions?volume=" + V11Doors.enc(SNIPE)), "the Editions").body();
        for (JsonNode e : list) {
            if (e.path("version").asInt() == 1 || snipe1.equals(e.path("cardId").asText())) {
                found.add("the Editions list Snipe@1: " + e);
            }
        }
        V11Doors.Reply ticks = d.get("cora", "/api/v1/stacks/" + V11Doors.enc(SNIPE) + "/ticks");
        V11Doors.clean(ticks, List.of(snipe1)).forEach(x -> found.add("ticks: " + x));
        V11Doors.Reply then = d.get("cora", "/api/v1/editions?volume=" + V11Doors.enc(SNIPE) + "&validAt=" + V11Doors.enc(beforeSnipe2.toString()));
        V11Doors.clean(then, List.of(snipe1, WORD)).forEach(x -> found.add("as of before the successor: " + x));
        if (then.status() == 200 && then.body().size() > 0) {
            found.add("as of before the successor the Volume shows an Edition: " + then);
        }
        V11Doors.Asked h = V11Doors.ask(d, ds, "cora", V11Doors.Request.get("/api/v1/editions/diff?volume=" + V11Doors.enc(SNIPE) + "&from=1&to=2"));
        V11Doors.Asked m = V11Doors.ask(d, ds, "cora", V11Doors.Request.get("/api/v1/editions/diff?volume=" + V11Doors.enc(SNIPE) + "&from=9&to=2"));
        V11Doors.same(h, m, null, null).forEach(x -> found.add("a diff naming Snipe@1: " + x));
        assertEquals(List.of(), found, "the Volume is shown from its successor on; the erased Edition is a number that is not there");
    }

    @Test
    @Order(8)
    @V11(key = "e7")
    void eachRefusalIsOneSentenceToAHolderOfTheRightAndTheMissingThingToOthers() throws Exception {
        erased();
        V11Doors.Door d = door();
        List<String> found = new ArrayList<>();
        // a key shared with an Edition not named: a scratch card under Dunlin@1's key
        String dunlinKey = V8Fixture.one(ds, "SELECT key_id FROM catalog_cards WHERE card_id = '" + dunlin1 + "'");
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, "
                + "signature, signing_key_id, signed_manifest, protection, key_id, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, 1, 'v=1,' || "
                + "call_number, repeat('a', 64), '\\x00', ?, '{}', 'ENVELOPE', ?, 'delta', 's', 'urn:dn:' || call_number || '@1' FROM library_nodes WHERE call_number = ?")) {
            c.setAutoCommit(true);
            ps.setString(1, V10Bank.KEY);
            ps.setString(2, dunlinKey);
            ps.setString(3, SCRATCH);
            ps.executeUpdate();
        }
        String open1 = V8Fixture.one(ds, "SELECT cc.card_id::text FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE n.call_number = '"
                + V11Bank.OPEN + "' AND cc.version_num = 1");
        refusal(d, "a shared key", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(dunlin1) + "]}", "An Edition named shares its key with an Edition not named: "
                + "name every Edition under the key.", found);
        refusal(d, "no key", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(open1) + "]}", "This Edition has no key, so it cannot be erased by key.shred.", found);
        // the newest while an older readable one remains: refused at the destruction, to the key custodian
        String newest = V11Bank.ok(d.post("piper", "/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(dunlin2) + "]}"), "proposing Dunlin@2")
                .body().path("erasureId").asText();
        V11Bank.approve(d, "coco", V11Bank.ok(d.post("piper", "/api/v1/erasures/" + newest + "/approve", "{}"), "filing Dunlin@2").body().path("changeId").asText());
        V11Doors.Reply refused = d.post("kim", "/api/v1/erasures/" + newest + "/editions/" + dunlin2 + "/destroy", "{}");
        String sentence = "Erase the older readable Editions of this Volume first: readers would otherwise fall back to them.";
        if (refused.status() / 100 == 2 || !sentence.equals(refused.detail())) {
            found.add("the newest Edition: " + refused);
        }
        String random = UUID.randomUUID().toString();
        V11Doors.same(V11Doors.ask(d, ds, "rita", V11Doors.Request.post("/api/v1/erasures/" + newest + "/editions/" + dunlin2 + "/destroy", "{}")),
                V11Doors.ask(d, ds, "rita", V11Doors.Request.post("/api/v1/erasures/" + random + "/editions/" + random + "/destroy", "{}")), newest, random)
                .forEach(x -> found.add("rita on the newest's destroy door: " + x));
        assertEquals(List.of(), found, "each refusal is its one sentence, and only to whoever holds the right");
    }

    /** A proposal piper hears refused with {@code sentence}, and rita hears as the missing erasure. */
    void refusal(V11Doors.Door d, String what, String body, String sentence, List<String> found) {
        V11Doors.Reply officer = d.post("piper", "/api/v1/erasures", body);
        if (officer.status() / 100 == 2 || !sentence.equals(officer.detail())) {
            found.add(what + ", to the officer: " + officer);
        }
        V11Doors.Reply rita = d.post("rita", "/api/v1/erasures", body), missing = d.get("rita", "/api/v1/erasures/" + UUID.randomUUID());
        if (rita.status() != 404 || !rita.detail().equals(missing.detail())) {
            found.add(what + ", to rita: " + rita + " against the missing erasure's " + missing);
        }
        if (V11Doors.clean(officer, List.of(dunlin1, V11Bank.OPEN, "Dunlin")).size() > 0 && !officer.detail().equals(sentence)) {
            found.add(what + ": the refusal names more than its sentence: " + officer);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------ controls

    @Test
    @Order(90)
    @V11(key = "planted-residue-tables", control = true)
    void aCanaryWordInAnAuditLineIsFoundByTheTablesSweep() throws Exception {
        erased();
        String node = V8Fixture.one(ds, "SELECT node_id FROM audit_log ORDER BY audit_id DESC LIMIT 1");
        V11Plants.residueInAudit(ds, WORD, node == null ? NODE : node);
        try {
            List<V11Sweep.Hit> hits = V11Sweep.tables(ds, canaries(), Set.of());
            assertTrue(hits.stream().anyMatch(h -> h.table().equals("audit_log") && h.canary().equals(WORD)), "e2's sweep must find the planted line: " + hits);
        } finally {
            V11Plants.removeResidueInAudit(ds);
        }
    }

    @Test
    @Order(91)
    @V11(key = "planted-residue-lake", control = true)
    void aLakeFileNamingTheErasedCardIsFoundByTheLakeSweep() throws Exception {
        erased();
        Path planted = V11Plants.residueInLake(lakeRoot(), UUID.fromString(curlew1));
        try {
            assertNotNull(planted);
            List<String> found = V11Sweep.inTheLake(lakeRoot(), List.of(curlew1), List.of());
            assertTrue(found.stream().anyMatch(x -> x.contains("v11-planted-residue")), "e4's sweep must find the planted file: " + found);
            assertFalse(V11Sweep.changed(lake4, V11Sweep.lake(lakeRoot()), table).isEmpty(), "and the listing shows it added");
        } finally {
            V11Plants.removeResidueInLake(lakeRoot());
        }
    }

    @Test
    @Order(92)
    @V11(key = "planted-residue-logs", control = true)
    void aCanaryWrittenThroughTheServersLoggerIsFoundByTheLogSweep(CapturedOutput output) throws Exception {
        erased();
        V11Plants.residueInLogs(WORD);
        List<String> found = V11Sweep.logs(output.getAll(), canaries());
        assertTrue(found.stream().anyMatch(x -> x.contains(WORD)), "e5's sweep must find the planted line: " + found);
    }
}
