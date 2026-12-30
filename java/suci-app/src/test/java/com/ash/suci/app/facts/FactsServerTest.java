// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.facts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.app.editions.EditionService;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.dock.lake.LakeTables;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Facts as data and document tables, end to end (Sprint 10): the {@code facts} step writes rows and the card's slice, the same document gives
 * the same {@code factsSha256}; {@code GET /api/v1/facts} answers only the Editions a reader sees now or as of a time, never counting what it
 * hides; an Edition's tables come back as JSON or CSV under its own read rules; the {@code lake-tables} job copies facts and tables after
 * publication, sealed under the Edition's key unless its protection is NONE; shredding takes the rows and the slice and leaves the lake cells
 * unreadable.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class FactsServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-facts10";
    static final String RISK = "ou=Risk,o=Bank", CREDIT = "ou=Credit," + RISK, OPS = "ou=Ops,o=Bank", OPS_STACK = "ou=Desk," + OPS;
    static final String RUN = HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;

    @Autowired
    MockMvc mvc;
    @Autowired
    EditionService editions;
    @Autowired
    LakeTables lakeTables;
    @Autowired
    PgEditionKeys keys;
    @Autowired
    javax.sql.DataSource shredDs;          // S17 review L13: a key.shred needs three people
    final ObjectMapper json = new ObjectMapper();

    static String volume(String stack, String v) {
        return "cn=" + v + "," + stack;
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_facts_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(CREDIT), NodeType.STACK, "Credit");
            dir.add(CallNumber.parse(OPS), NodeType.WING, "Ops");
            dir.add(CallNumber.parse(OPS_STACK), NodeType.STACK, "Desk");
            for (String[] v : List.of(new String[] {CREDIT, "Policy"}, new String[] {CREDIT, "Twin"}, new String[] {CREDIT, "Chunks"}, new String[] {CREDIT, "Off"}, new String[] {CREDIT, "Seek"}, new String[] {CREDIT, "SeekEnglish"}, new String[] {CREDIT, "Pdf"}, new String[] {OPS_STACK, "SeekHidden"},
                    new String[] {CREDIT, "ChunksPlain"}, new String[] {CREDIT, "Plain"},
                    new String[] {CREDIT, "Versions"}, new String[] {CREDIT, "Shred"}, new String[] {OPS_STACK, "Hidden"})) {
                dir.add(CallNumber.parse(volume(v[0], v[1])), NodeType.VOLUME, v[1]);
            }
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                st.execute("INSERT INTO encryption_policies (node_id, mode, set_by) SELECT node_id, 'NONE', 'setup' FROM library_nodes "
                        + "WHERE call_number IN ('" + volume(CREDIT, "Plain") + "', '" + volume(CREDIT, "ChunksPlain") + "')");     // a Volume whose Editions have no key
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"wes", "writer", "o=Bank"}, new String[] {"rita", "reader", RISK}, new String[] {"adam", "admin", RISK},
                    new String[] {"cleo", "compliance-officer", "o=Bank"},
                    new String[] {"olga", "reader", OPS}, new String[] {"noah", null, null})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                if (p[1] != null) {
                    ac.assignRole(p[0], p[1], CallNumber.parse(p[2]), before, "setup");
                }
            }
        }
        registry.add("suci.node.id", () -> "facts-1");
        registry.add("suci.node.address", () -> "http://localhost:19496");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-facts-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.dock.poll-millis", () -> "200");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            } catch (Exception ignored) {
                // a throwaway database on a test server
            }
        }));
    }

    @AfterAll
    static void cleanUp() throws Exception {
        if (testHome != null && java.nio.file.Files.exists(testHome)) {
            try (var all = java.nio.file.Files.walk(testHome)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    java.nio.file.Files.deleteIfExists(f);
                }
            }
        }
    }

    static String bearer(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(3600), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    static String doc(String canary, String limit) {
        return "---\ntitle: Limits " + canary + "\n---\n# Limits\n\nThe CET1 ratio must be at least 4.5%. Large exposures must not exceed "
                + limit + ".\n\n## Desks\n\n| Desk | Limit (EUR m) | Usage % | Owner |\n|---|---:|---:|---|\n| Rates | 120 | 64.5 | " + canary
                + " |\n| FX | 80 | 12 | Ann |\n";
    }

    /** Uploads a Markdown Edition and waits for its acquisition; returns the upload's answer with the acquisition's final state. */
    JsonNode publish(String volume, String text, boolean encrypt) throws Exception {
        return publish(volume, text.getBytes(StandardCharsets.UTF_8), "text/markdown", encrypt);
    }

    JsonNode publish(String volume, byte[] content, String type, boolean encrypt) throws Exception {
        JsonNode up = json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", volume).param("encrypt", String.valueOf(encrypt))
                .header("Authorization", bearer("wes")).contentType(MediaType.parseMediaType(type)).content(content))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String id = up.get("acquisition").get("acquisitionId").asText();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            JsonNode a = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + id).header("Authorization", bearer("wes"))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            if (!"RUNNING".equals(a.get("state").asText())) {
                assertEquals("DONE", a.get("state").asText(), a.toString());
                ((com.fasterxml.jackson.databind.node.ObjectNode) up).set("saga", a);
                return up;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("acquisition " + id + " did not finish");
    }

    static JsonNode step(JsonNode up, String name) {
        for (JsonNode s : up.get("saga").get("steps")) {
            if (s.get("step").asText().equals(name)) {
                return s;
            }
        }
        throw new AssertionError("no step " + name);
    }

    ResultActions facts(String who, String query) throws Exception {
        return mvc.perform(get("/api/v1/facts" + query).header("Authorization", bearer(who)));
    }

    JsonNode read(ResultActions r) throws Exception {
        return json.readTree(r.andReturn().getResponse().getContentAsString());
    }

    List<String> sql(String query) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(query)) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        }
    }

    /** The database's clock, so an as-of boundary never depends on this JVM's clock or a sleep. */
    String dbNow() throws Exception {
        return sql("SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')").getFirst();
    }

    static List<String> cards(JsonNode answer) {
        List<String> out = new ArrayList<>();
        answer.get("facts").forEach(f -> {
            if (!out.contains(f.get("cardId").asText())) {
                out.add(f.get("cardId").asText());
            }
        });
        return out;
    }

    void awaitLake(String card) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            List<String> s = sql("SELECT state FROM suci.work_queue WHERE kind = 'lake-tables' AND payload->>'card' = '" + card + "'");
            if (s.equals(List.of("DONE"))) {
                return;
            }
            assertFalse(s.contains("FAILED"), sql("SELECT error FROM suci.work_queue WHERE kind = 'lake-tables' AND payload->>'card' = '" + card + "'")
                    .toString());
            Thread.sleep(100);
        }
        throw new AssertionError("the lake-tables job of " + card + " did not finish");
    }

    // --------------------------------------------------------------------------------------------------------------------------- tests

    @Test
    void theFactsStepWritesRowsAndASliceAndTheSameDocumentGivesTheSameHash() throws Exception {
        String canary = "FACTCANARY" + RUN + "A";
        JsonNode a = publish(volume(CREDIT, "Policy"), doc(canary, "EUR 250m"), true);
        JsonNode b = publish(volume(CREDIT, "Twin"), doc(canary, "EUR 250m"), true);
        JsonNode fa = step(a, "facts"), fb = step(b, "facts");
        assertEquals("DONE", fa.get("state").asText(), fa.toString());
        assertEquals(List.of("6"), sql("SELECT count(*) FROM suci.facts WHERE card_id = '" + a.get("cardId").asText() + "'"));
        assertTrue(fa.get("detail").get("quads").asInt() > 6 * 6, fa.toString());
        assertEquals(fa.get("detail").get("factsSha256").asText(), fb.get("detail").get("factsSha256").asText(), "the same document, the same facts");
        assertNotEquals(fa.get("detail").get("sliceSha256").asText(), fb.get("detail").get("sliceSha256").asText(), "each card's own slice");
        String card = a.get("cardId").asText();
        assertEquals(List.of("DOMAIN|" + card + "|true"), sql("SELECT tier || '|' || card_id || '|' || (kg_id IS NULL) FROM suci.rdf_graphs WHERE iri = "
                + "'urn:kg:facts/" + card + "'"));
        assertEquals(List.of("AMOUNT|<=|250000000|EUR|urn:suci:vocab:LargeExposure"), sql("SELECT kind || '|' || op || '|' || value || '|' || currency "
                + "|| '|' || concept_iri FROM suci.facts WHERE card_id = '" + card + "' AND currency = 'EUR' AND table_ref IS NULL"),
                "'must not exceed', of the large exposures before it");
        assertEquals(List.of("t=1,r=1,c=2|120000000"), sql("SELECT table_ref || '|' || value FROM suci.facts WHERE card_id = '" + card
                + "' AND value_text = '120'"));
        assertTrue(fa.get("detail").get("found").has("PERCENT"));
    }

    @Test
    void theIndexStepStoresPassagesSealedUnderTheEditionsKeyAndShreddingTakesThem() throws Exception {
        String canary = "CHUNKCANARY" + RUN;
        JsonNode a = publish(volume(CREDIT, "Chunks"), doc(canary, "EUR 251m"), true), b = publish(volume(CREDIT, "ChunksPlain"), doc(canary, "EUR 251m"), false);
        JsonNode ia = step(a, "index"), ib = step(b, "index");
        assertEquals("DONE", ia.get("state").asText(), ia.toString());
        assertEquals(ia.get("detail").get("chunksSha256"), ib.get("detail").get("chunksSha256"), "the same document, the same passages, sealed or not");
        UUID sealed = UUID.fromString(a.get("cardId").asText()), plain = UUID.fromString(b.get("cardId").asText());
        String keyId = a.get("keyId").asText();
        List<com.ash.suci.persistence.PgChunks.Row> rows, open;
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement()) {
            st.execute("SET search_path = suci");
            rows = com.ash.suci.persistence.PgChunks.of(c, sealed);
            open = com.ash.suci.persistence.PgChunks.of(c, plain);
        }
        assertEquals(ia.get("detail").get("chunks").asInt(), rows.size());
        assertTrue(open.stream().anyMatch(r -> r.content().contains(canary)), "protection NONE: plain, as the Edition is");
        for (int i = 0; i < rows.size(); i++) {
            var r = rows.get(i);
            assertEquals(null, r.content(), "no plaintext beside the sealed one");
            byte[] text = Envelope.open(keys.open(keyId).dataKey(), r.sealed(), com.ash.suci.app.search.IndexStep.aad(sealed, i, keyId));
            assertEquals(open.get(i).content(), new String(text, StandardCharsets.UTF_8), "the Edition's key opens it");
            assertEquals(open.get(i).sha256(), r.sha256());
        }
        com.ash.suci.app.ShredApproval.destroy(keys, shredDs, keyId, "key-custodian");
        assertEquals(List.of("0"), sql("SELECT count(*) FROM suci.catalog_chunks WHERE card_id = '" + sealed + "'"), "shredded with the Edition");
        assertEquals(List.of(String.valueOf(open.size())), sql("SELECT count(*) FROM suci.catalog_chunks WHERE card_id = '" + plain + "'"), "and only that one");
    }

    ResultActions indexing(String who, String node, boolean on) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v1/search/indexing").header("Authorization", bearer(who))
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(java.util.Map.of("node", node, "indexed", on, "reason", "a test"))));
    }

    @Test
    void searchIsTurnedOffAtOnceAndOnAgainOnlyByTwoPeople() throws Exception {
        String off = volume(CREDIT, "Off");
        String card = publish(off, doc("OFFCANARY" + RUN, "EUR 252m"), true).get("cardId").asText();
        String count = "SELECT count(*) FROM suci.catalog_chunks WHERE card_id = '";
        assertNotEquals(List.of("0"), sql(count + card + "'"));
        indexing("rita", off, false).andExpect(status().isForbidden());
        indexing("olga", off, false).andExpect(status().isNotFound());
        indexing("adam", off, false).andExpect(status().isOk());
        assertEquals(List.of("0"), sql(count + card + "'"), "its passages went at once");
        JsonNode again = publish(off, doc("OFFCANARY" + RUN + "B", "EUR 252m"), true);
        assertEquals("search is turned off here", step(again, "index").get("detail").get("skipped").asText(), step(again, "index").toString());
        assertEquals(List.of("0"), sql(count + again.get("cardId").asText() + "'"));
        JsonNode change = json.readTree(indexing("adam", off, true).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString());
        assertEquals(List.of("1"), sql("SELECT count(*) FROM suci.search_off"), "still off until a second person agrees");
        mvc.perform(post("/api/v1/admin/changes/" + change.get("changeId").asText() + "/approve").header("Authorization", bearer("cleo"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"agreed\"}")).andExpect(status().isOk());
        assertEquals(List.of("0"), sql("SELECT count(*) FROM suci.search_off"));
        assertNotEquals(List.of("0"), sql(count + publish(off, doc("OFFCANARY" + RUN + "C", "EUR 252m"), true).get("cardId").asText() + "'"), "indexed again");
        indexing("adam", off, true).andExpect(status().isConflict());
    }

    JsonNode search(String who, String text, Object... more) throws Exception {
        java.util.Map<String, Object> q = new java.util.HashMap<>(java.util.Map.of("query", text));
        for (int i = 0; i < more.length; i += 2) {
            q.put(more[i].toString(), more[i + 1]);
        }
        return json.readTree(mvc.perform(post("/api/v1/search").header("Authorization", bearer(who)).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(q))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    static byte[] pdf(String... pages) throws Exception {
        try (var d = new org.apache.pdfbox.pdmodel.PDDocument(); var out = new java.io.ByteArrayOutputStream()) {
            var font = new org.apache.pdfbox.pdmodel.font.PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA);
            for (String text : pages) {
                var page = new org.apache.pdfbox.pdmodel.PDPage();
                d.addPage(page);
                try (var c = new org.apache.pdfbox.pdmodel.PDPageContentStream(d, page)) {
                    c.beginText();
                    c.setFont(font, 10);
                    c.newLineAtOffset(60, 700);
                    c.showText(text);
                    c.endText();
                }
            }
            d.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void aPdfIsReadLikeAnyDocumentAndFoundByItsWordsUntilItIsShredded() throws Exception {
        String canary = "PDFCANARY" + RUN;
        byte[] content = pdf("The first page is about something else.", "Large exposures to " + canary + " must not exceed EUR 270 million.");
        String text = new com.ash.suci.dock.extract.DocumentText(new com.ash.suci.dock.extract.PdfText(com.ash.suci.dock.extract.PdfText.Settings.DEFAULT))
                .read(content, "application/pdf").text();
        JsonNode first = publish(volume(CREDIT, "Pdf"), content, "application/pdf", true);
        String card = first.get("cardId").asText();
        JsonNode extract = step(first, "extract").get("detail");
        assertFalse(extract.get("skipped").asBoolean(), extract.toString());
        assertEquals(com.ash.suci.dock.extract.PdfText.EXTRACTOR, extract.get("extractor").asText());
        String second = extract.get("pages").get(1).asText();
        assertEquals("page=2;char=" + text.indexOf("Large") + "," + text.length(), second);

        JsonNode hits = search("rita", canary.toLowerCase());
        assertEquals(List.of(card), cardsIn(hits), hits.toString());
        String span = hits.get("hits").get(0).get("chunk").get("span").asText();
        String[] ab = span.substring("char=".length()).split(",");
        assertTrue(text.substring(Integer.parseInt(ab[0]), Integer.parseInt(ab[1])).contains(canary), span);
        String amount = sql("SELECT span_ref FROM suci.extractions WHERE card_id = '" + card + "' AND tier = 1 AND kind = 'AMOUNT'").getFirst();
        ab = amount.substring("char=".length()).split(",");
        assertEquals("EUR 270 million", text.substring(Integer.parseInt(ab[0]), Integer.parseInt(ab[1])), "the same text in Tier 1 as in the index");
        assertEquals(1, read(facts("rita", "?currency=EUR&min=270000000&max=270000000").andExpect(status().isOk())).get("count").asInt());
        assertEquals(List.of(com.ash.suci.dock.extract.Quantities.extractor(com.ash.suci.dock.extract.PdfText.EXTRACTOR)),
                sql("SELECT DISTINCT extractor FROM suci.facts WHERE card_id = '" + card + "'"));

        JsonNode again = publish(volume(CREDIT, "Pdf"), content, "application/pdf", true);
        for (String[] same : List.of(new String[] {"extract", "resultSha256"}, new String[] {"facts", "factsSha256"}, new String[] {"index", "chunksSha256"})) {
            assertEquals(step(first, same[0]).get("detail").get(same[1]), step(again, same[0]).get("detail").get(same[1]), same[0]);
        }
        com.ash.suci.app.ShredApproval.destroy(keys, shredDs, first.get("keyId").asText(), "key-custodian");
        com.ash.suci.app.ShredApproval.destroy(keys, shredDs, again.get("keyId").asText(), "key-custodian");
        assertEquals(List.of(), cardsIn(search("rita", canary)));
        assertEquals(List.of(), residues(canary), "the shredded text is gone from every table");
    }

    @Test
    void searchFindsOnlyWhatTheReaderSeesNowAndThen() throws Exception {
        String canary = "SEEKCANARY" + RUN, vol = volume(CREDIT, "Seek");
        JsonNode first = publish(vol, doc(canary + " crédit", "EUR 260m"), true);
        String mine = first.get("cardId").asText();
        publish(volume(OPS_STACK, "SeekHidden"), doc(canary + " " + canary + " crédit", "EUR 260m"), true);
        JsonNode r = search("rita", canary.toLowerCase() + " CREDIT");
        assertEquals(List.of(mine), cardsIn(r), "hers and not the better match she may not read: " + r);
        JsonNode chunk = r.get("hits").get(0).get("chunk");
        JsonNode h = chunk.get("highlights").get(0);
        assertEquals(canary, chunk.get("snippet").asText().substring(h.get(0).asInt(), h.get(1).asInt()), chunk.toString());
        assertFalse(r.get("truncated").asBoolean(), "nor a hint that there is more");
        assertEquals(List.of(), cardsIn(search("noah", canary)));
        assertEquals(1, cardsIn(search("olga", canary)).size());
        assertFalse(cardsIn(search("olga", canary)).contains(mine));
        assertEquals(List.of(mine), cardsIn(search("rita", canary, "under", vol)));
        mvc.perform(post("/api/v1/search").header("Authorization", bearer("rita")).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("query", canary, "under", OPS)))).andExpect(status().isNotFound());
        for (String bad : List.of("{}", "[]", "{\"query\":\"--\"}", "{\"query\":\"x\",\"limit\":0}", "{\"query\":\"x\",\"validAt\":\"2999-01-01T00:00:00Z\"}", "{\"query\":\"x\",\"y\":1}")) {
            mvc.perform(post("/api/v1/search").header("Authorization", bearer("rita")).contentType(MediaType.APPLICATION_JSON).content(bad))
                    .andExpect(status().isBadRequest());
        }
        assertEquals(List.of("0"), sql("SELECT count(*) FROM suci.audit_log WHERE target ILIKE '%" + canary + "%' OR detail::text ILIKE '%" + canary + "%'"),
                "the audit log never has the query");

        String english = publish(volume(CREDIT, "SeekEnglish"), doc("SEEKENGLISH" + RUN, "EUR 262m").replaceFirst("---\n", "---\nlang: en\n"), true).get("cardId").asText();
        assertEquals(List.of(english), cardsIn(search("rita", "exposure SEEKENGLISH" + RUN, "limit", 1)), "ranked first among every language's");
        JsonNode forms = search("rita", "exceeding", "under", volume(CREDIT, "SeekEnglish"));
        assertEquals(List.of(english), cardsIn(forms), "another form of 'exceed': " + forms);
        assertEquals(1, forms.get("hits").get(0).get("chunk").get("highlights").size());

        String then = dbNow();
        String second = publish(vol, doc("SEEKSECOND" + RUN, "EUR 261m"), true).get("cardId").asText();
        assertEquals(List.of(), cardsIn(search("rita", canary)), "the replaced Edition is not found");
        assertEquals(List.of(second), cardsIn(search("rita", "SEEKSECOND" + RUN)));
        assertEquals(List.of(mine), cardsIn(search("rita", canary, "validAt", then, "knownAt", then)), "but is, as of then");
        assertEquals(List.of(), cardsIn(search("rita", "SEEKSECOND" + RUN, "validAt", then, "knownAt", then)));
        assertEquals(List.of(), cardsIn(search("noah", canary, "validAt", then, "knownAt", then)));
        com.ash.suci.app.ShredApproval.destroy(keys, shredDs, first.get("keyId").asText(), "key-custodian");
        assertEquals(List.of(), cardsIn(search("rita", canary, "validAt", then, "knownAt", then)), "shredded: found at no time");
    }

    static List<String> cardsIn(JsonNode answer) {
        List<String> out = new java.util.ArrayList<>();
        answer.get("hits").forEach(h -> {
            if (!out.contains(h.get("cardId").asText())) {
                out.add(h.get("cardId").asText());
            }
        });
        return out;
    }

    @Test
    void theFactsApiAnswersOnlyTheEditionsAReaderSees() throws Exception {
        String shown = publish(volume(CREDIT, "Policy"), doc("FACTCANARY" + RUN + "B", "EUR 251m"), true).get("cardId").asText();
        String hidden = publish(volume(OPS_STACK, "Hidden"), doc("FACTCANARY" + RUN + "C", "EUR 999m"), true).get("cardId").asText();

        JsonNode rita = read(facts("rita", "?currency=EUR&min=999000000").andExpect(status().isOk()));
        assertEquals(0, rita.get("count").asInt(), "the hidden Edition's limit is never counted: " + rita);
        JsonNode olga = read(facts("olga", "?currency=EUR&min=999000000").andExpect(status().isOk()));
        assertEquals(List.of(hidden), cards(olga));
        assertEquals(1, olga.get("count").asInt());
        assertTrue(cards(read(facts("rita", "?concept=urn:suci:vocab:LargeExposure&limit=1000").andExpect(status().isOk()))).contains(shown));
        assertFalse(cards(read(facts("rita", "?limit=1000").andExpect(status().isOk()))).contains(hidden));
        assertEquals(0, read(facts("noah", "").andExpect(status().isOk())).get("count").asInt(), "no card, no facts");

        // a hidden node answers as one that does not exist
        String hiddenUnder = read(facts("rita", "?under=" + OPS).andExpect(status().isNotFound())).get("detail").asText();
        String missing = read(facts("rita", "?under=ou=Nowhere,o=Bank").andExpect(status().isNotFound())).get("detail").asText();
        assertEquals(hiddenUnder.replace(OPS, "X"), missing.replace("ou=Nowhere,o=Bank", "X"));
        assertTrue(cards(read(facts("rita", "?under=" + CREDIT + "&limit=1000").andExpect(status().isOk()))).contains(shown));

        // paging: a page, then the rest from its cursor, never the same row twice
        JsonNode page = read(facts("rita", "?limit=2").andExpect(status().isOk()));
        assertTrue(page.get("truncated").asBoolean());
        JsonNode rest = read(facts("rita", "?limit=1000&cursor=" + page.get("next").asText()).andExpect(status().isOk()));
        JsonNode all = read(facts("rita", "?limit=1000").andExpect(status().isOk()));
        assertEquals(all.get("count").asInt(), 2 + rest.get("count").asInt());

        // a range filter and a kind
        for (JsonNode f : read(facts("rita", "?kind=PERCENT&min=10&max=70").andExpect(status().isOk())).get("facts")) {
            assertEquals("PERCENT", f.get("kind").asText());
            assertTrue(Double.parseDouble(f.get("value").asText()) >= 10 && Double.parseDouble(f.get("value").asText()) <= 70, f.toString());
        }
        facts("rita", "?currency=eur").andExpect(status().isBadRequest());
        facts("rita", "?kind=MONEY").andExpect(status().isBadRequest());
        facts("rita", "?min=lots").andExpect(status().isBadRequest());
        facts("rita", "?cursor=nope").andExpect(status().isBadRequest());
        facts("rita", "?knownAt=2999-01-01T00:00:00Z").andExpect(status().isBadRequest());
        assertTrue(sql("SELECT outcome FROM suci.audit_log WHERE action = 'facts.query' AND principal_id = 'rita'").containsAll(List.of("ALLOWED", "DENIED")));
    }

    @Test
    void asOfReadsShowTheEditionThenAndNothingRecordedLater() throws Exception {
        String before = dbNow();
        String v1 = publish(volume(CREDIT, "Versions"), doc("FACTCANARY" + RUN + "D", "EUR 301m"), true).get("cardId").asText();
        String between = dbNow();
        String v2 = publish(volume(CREDIT, "Versions"), doc("FACTCANARY" + RUN + "E", "EUR 302m"), true).get("cardId").asText();
        JsonNode now = read(facts("rita", "?currency=EUR&min=301000000&max=302000000").andExpect(status().isOk()));
        assertEquals(List.of(v2), cards(now), "the Edition in effect now, not the one it superseded");
        JsonNode then = read(facts("rita", "?currency=EUR&min=301000000&max=302000000&validAt=" + between + "&knownAt=" + between)
                .andExpect(status().isOk()));
        assertEquals(List.of(v1), cards(then), "as of between the two: the first");
        JsonNode earlier = read(facts("rita", "?currency=EUR&min=301000000&max=302000000&validAt=" + before + "&knownAt=" + before)
                .andExpect(status().isOk()));
        assertEquals(0, earlier.get("count").asInt(), "as of before either: none");
    }

    @Test
    void tablesComeBackAsJsonOrCsvUnderTheEditionsReadRules() throws Exception {
        String canary = "FACTCANARY" + RUN + "F";
        String card = publish(volume(CREDIT, "Policy"), doc(canary, "EUR 252m").replace("| FX | 80 | 12 | Ann |", "| FX | 80 | 12 | =HYPERLINK(1) |"), true)
                .get("cardId").asText();
        JsonNode list = json.readTree(mvc.perform(get("/api/v1/editions/" + card + "/tables").header("Authorization", bearer("rita")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals(1, list.get("count").asInt());
        assertEquals("Desks", list.get("tables").get(0).get("label").asText());
        JsonNode one = json.readTree(mvc.perform(get("/api/v1/editions/" + card + "/tables/1").header("Authorization", bearer("rita")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals(canary, one.get("rows").get(0).get(3).asText());
        String csv = mvc.perform(get("/api/v1/editions/" + card + "/tables/1").param("format", "csv").header("Authorization", bearer("rita")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertEquals("Desk,Limit (EUR m),Usage %,Owner\r\nRates,120,64.5," + canary + "\r\nFX,80,12,'=HYPERLINK(1)\r\n", csv, "a formula is never run");
        mvc.perform(get("/api/v1/editions/" + card + "/tables/2").header("Authorization", bearer("rita"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/editions/" + card + "/tables").param("format", "xml").header("Authorization", bearer("rita")))
                .andExpect(status().isBadRequest());
        String hidden = mvc.perform(get("/api/v1/editions/" + card + "/tables/1").header("Authorization", bearer("olga"))).andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();
        String ghost = mvc.perform(get("/api/v1/editions/" + UUID.randomUUID() + "/tables/1").header("Authorization", bearer("olga")))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        assertEquals(json.readTree(ghost).get("detail"), json.readTree(hidden).get("detail"), "a hidden Edition is one that does not exist");
    }

    @Test
    @com.ash.suci.app.LakeParity
    void theLakeCopiesAreSealedUnlessProtectionIsNoneAndShreddingLeavesThemUnreadable() throws Exception {
        String sealedCanary = "FACTCANARY" + RUN + "G", plainCanary = "FACTCANARY" + RUN + "H";
        JsonNode sealedUp = publish(volume(CREDIT, "Shred"), doc(sealedCanary, "EUR 253m"), true);
        JsonNode plainUp = publish(volume(CREDIT, "Plain"), doc(plainCanary, "EUR 254m"), false);
        String sealed = sealedUp.get("cardId").asText(), plain = plainUp.get("cardId").asText();
        assertEquals("[\"lake-tables\"]", step(sealedUp, "publish").get("detail").get("jobs").toString(), "queued as it was published");
        awaitLake(sealed);
        awaitLake(plain);
        UUID library = editions.card(UUID.fromString(plain)).orElseThrow().libraryId();

        List<JsonNode> plainFacts = lakeTables.read(library, LakeTables.FACTS, plain), plainRows = lakeTables.read(library, LakeTables.TABLES, plain);
        assertEquals(6, plainFacts.size());
        assertEquals(2, plainRows.size(), "one lake row per table row");
        assertTrue(plainRows.toString().contains(plainCanary), "protection NONE: readable by outside engines: " + plainRows);
        assertTrue(plainFacts.stream().anyMatch(f -> "EUR 254m".equals(f.path("value_text").asText())));

        List<JsonNode> sealedFacts = lakeTables.read(library, LakeTables.FACTS, sealed), sealedRows = lakeTables.read(library, LakeTables.TABLES, sealed);
        assertEquals(6, sealedFacts.size());
        assertEquals(2, sealedRows.size());
        assertFalse((sealedFacts.toString() + sealedRows).contains(sealedCanary), "sealed: no plaintext");
        assertFalse(sealedFacts.toString().contains("253000000") || sealedFacts.toString().contains("EUR 253m"), "no value, promoted or not");
        for (JsonNode f : sealedFacts) {
            assertTrue(f.path("value_text").isMissingNode() && f.path("kind").isMissingNode(), "only keys beside the payload: " + f);
        }
        String keyId = sealedUp.get("keyId").asText();
        JsonNode row = sealedRows.stream().filter(r -> r.get("row_index").asInt() == 1).findFirst().orElseThrow();
        byte[] opened = Envelope.open(keys.open(keyId).dataKey(), Base64.getDecoder().decode(row.get("payload").asText()),
                LakeTables.aad(LakeTables.TABLES, row.get("row_id").asText()) + "|" + keyId);
        assertTrue(new String(opened, StandardCharsets.UTF_8).contains(sealedCanary), "the Edition's key opens it");

        // shredding: the facts rows, the extractions and the slice go; the lake cells stay ciphertext nobody can open
        com.ash.suci.app.ShredApproval.destroy(keys, shredDs, keyId, "key-custodian");
        assertEquals(List.of("0"), sql("SELECT count(*) FROM suci.facts WHERE card_id = '" + sealed + "'"));
        assertEquals(List.of("0"), sql("SELECT count(*) FROM suci.extractions WHERE card_id = '" + sealed + "'"));
        assertEquals(List.of("true"), sql("SELECT (dropped_at IS NOT NULL)::text FROM suci.rdf_graphs WHERE iri = 'urn:kg:facts/" + sealed + "'"));
        assertThrows(RuntimeException.class, () -> keys.open(keyId));
        assertFalse(lakeTables.read(library, LakeTables.TABLES, sealed).toString().contains(sealedCanary));
        assertEquals(0, read(facts("rita", "?currency=EUR&min=253000000&max=253000000").andExpect(status().isOk())).get("count").asInt());

        // the canary (planted in the title and a table cell): in no text, JSON or byte column of any table, and in no byte of any lake file the test wrote (S10 gate)
        assertEquals(List.of(), residues(sealedCanary), "the shredded Edition's canary is gone from every table");
        assertEquals(List.of(), lakeFilesHolding(sealedCanary), "and from every lake file");
        assertFalse(residues(plainCanary).isEmpty(), "the scan finds a canary that is there (an Edition not shredded)");
        assertFalse(lakeFilesHolding(plainCanary).isEmpty(), "the scan finds a canary that is there (protection NONE)");
    }

    /** Every {@code table.column} in schema {@code suci} whose text, varchar, JSON, array or bytea values contain the canary. */
    List<String> residues(String canary) throws Exception {
        List<String> found = new ArrayList<>();
        List<String> columns = sql("SELECT table_name || '|' || column_name || '|' || data_type FROM information_schema.columns c "
                + "WHERE table_schema = 'suci' AND data_type IN ('text', 'character varying', 'character', 'jsonb', 'json', 'bytea', 'ARRAY') "
                + "AND EXISTS (SELECT 1 FROM information_schema.tables t WHERE t.table_schema = c.table_schema AND t.table_name = c.table_name "
                + "AND t.table_type = 'BASE TABLE') ORDER BY 1");
        assertTrue(columns.size() > 50, "the scan sees the schema: " + columns.size());
        for (String col : columns) {
            String[] p = col.split("\\|");
            String test = "bytea".equals(p[2]) ? "position(convert_to('" + canary + "', 'UTF8') in \"" + p[1] + "\") > 0"
                    : "\"" + p[1] + "\"::text LIKE '%" + canary + "%'";
            if (!sql("SELECT count(*) FROM suci.\"" + p[0] + "\" WHERE " + test).equals(List.of("0"))) {
                found.add(p[0] + "." + p[1]);
            }
        }
        return found;
    }

    /** The lake files under the test's home whose raw bytes contain the canary. */
    static List<String> lakeFilesHolding(String canary) throws Exception {
        byte[] needle = canary.getBytes(StandardCharsets.UTF_8);
        List<String> found = new ArrayList<>();
        try (var all = java.nio.file.Files.walk(testHome)) {
            for (var f : all.filter(java.nio.file.Files::isRegularFile).toList()) {
                byte[] b = java.nio.file.Files.readAllBytes(f);
                outer:
                for (int i = 0; i + needle.length <= b.length; i++) {
                    for (int j = 0; j < needle.length; j++) {
                        if (b[i + j] != needle[j]) {
                            continue outer;
                        }
                    }
                    found.add(testHome.relativize(f).toString());
                    break;
                }
            }
        }
        return found;
    }

    @Test
    void erasingByCardTakesWhatWasReadOutOfAnEditionWithNoKey() throws Exception {
        String card = publish(volume(CREDIT, "Plain"), doc("FACTCANARY" + RUN + "I", "EUR 255m"), false).get("cardId").asText();
        assertNotEquals(List.of("0"), sql("SELECT count(*) FROM suci.facts WHERE card_id = '" + card + "'"));
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            try (Statement st = c.createStatement()) {
                st.execute("SET search_path TO suci, public");
            }
            c.setAutoCommit(false);
            PgEditionKeys.eraseDerived(c, List.of(UUID.fromString(card)));
            c.commit();
        }
        assertEquals(List.of("0"), sql("SELECT count(*) FROM suci.facts WHERE card_id = '" + card + "'"));
        assertEquals(List.of("0"), sql("SELECT count(*) FROM suci.extractions WHERE card_id = '" + card + "'"));
    }
}
