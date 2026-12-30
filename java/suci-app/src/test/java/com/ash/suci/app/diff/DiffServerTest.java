// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.diff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgPeople;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The diff's REST door in the server (S16 §2, §5): a reader gets the diff, numbers first; a Volume they may not read, an Edition that is not
 * there and a shredded one are the same 404, byte for byte; an agent sees a diff only when the person behind it could; every answer is one
 * {@code edition.diff} audit line with references only. The publish follower and the compute worker run on their own beside it, so a first
 * answer may be the 202 of a pending diff, which the worker then settles.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext          // its pool is given back: the test server allows 100 connections
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class DiffServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-diff";
    static final String RISK = "ou=Risk,o=Bank", HR = "ou=HR,o=Bank", STACK = "ou=S," + RISK, V = "cn=V," + STACK;
    static final String TITLE = "Market Risk Limits Policy";
    static final String OLD = "The VaR limit for the trading desk is EUR 12m at 99% confidence over one day.";
    static final String NEW = "The VaR limit for the trading desk is EUR 10m at 99% confidence over one day.";
    static String admin, name, url, user, pw;
    static Path testHome;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_diffs_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource seed = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(seed);
            dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(HR), NodeType.WING, "HR");
            dir.add(CallNumber.parse(STACK), NodeType.STACK, "S");
            dir.add(CallNumber.parse(V), NodeType.VOLUME, "V");
            PgAccessControl ac = new PgAccessControl(seed);
            Instant past = Instant.now().minusSeconds(3600);
            ac.addPrincipal("rita", PrincipalKind.USER, "rita");
            ac.assignRole("rita", "reader", CallNumber.parse(RISK), past, "setup");
            ac.addPrincipal("hana", PrincipalKind.USER, "hana");
            ac.assignRole("hana", "reader", CallNumber.parse(HR), past, "setup");
            PgPeople people = new PgPeople(seed);
            people.add("bot", "AGENT", "Rita's assistant", null, "rita");
            ac.assignRole("bot", "agent", CallNumber.parse("o=Bank"), past, "setup");
            people.add("hbot", "AGENT", "Hana's assistant", null, "hana");
            ac.assignRole("hbot", "agent", CallNumber.parse("o=Bank"), past, "setup");
            try (Connection c = seed.getConnection()) {
                exec(c, "INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-diff', 'diffs-1', '\\x00', '\\x00', 'LOCAL')");
                edition(c, 1, OLD, "12000000");
                edition(c, 2, NEW, "10000000");
                UUID v3 = edition(c, 3, NEW, "10000000");
                exec(c, "INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + v3 + "', 'SHREDDED', 'test')");
            }
        }
        testHome = Files.createTempDirectory("suci-diffs-home");
        registry.add("suci.node.id", () -> "diffs-1");
        registry.add("suci.node.address", () -> "http://localhost:19497");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        registry.add("suci.home", testHome::toString);
        registry.add("suci.lake.root", () -> testHome.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.search.embed.models-dir", () -> testHome.resolve("no-models").toString());
        registry.add("suci.diff.follow-millis", () -> "200");
        registry.add("suci.diff.compute-millis", () -> "200");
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
        for (int attempt = 0; testHome != null && Files.exists(testHome) && attempt < 20; attempt++) {
            try (var all = Files.walk(testHome)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    Files.deleteIfExists(f);
                }
            } catch (java.io.IOException | java.io.UncheckedIOException e) {
                Thread.sleep(250);
            }
        }
    }

    /** A published Edition of V with a title, one sentence and the number in it, straight into the catalogue: the Dock is not under test. */
    static UUID edition(Connection c, int version, String sentence, String value) throws Exception {
        UUID card;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                + "signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, ?, ?, repeat('a', 64), '\\x00', 'sk-diff', '{}', "
                + "'NONE', 'delta', 's', ? FROM library_nodes WHERE call_number = ? RETURNING card_id")) {
            ps.setInt(1, version);
            ps.setString(2, "v=" + version + "," + V);
            ps.setString(3, "urn:dn:v=" + version + "," + V);
            ps.setString(4, V);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                card = rs.getObject(1, UUID.class);
            }
        }
        int at = 0;
        for (String[] p : List.of(new String[] {"0", TITLE}, new String[] {"1", sentence})) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_chunks (card_id, card_no, ordinal, kind, lang, heading, span_ref, words, chunk_sha256, "
                    + "chunker_version, content) SELECT card_id, card_no, ?, 'TEXT', 'en', '', ?, ?, ?, 'c1', ? FROM catalog_cards WHERE card_id = ?")) {
                ps.setInt(1, Integer.parseInt(p[0]));
                ps.setString(2, "char=" + at + "," + (at + p[1].length()));
                ps.setInt(3, p[1].split("\\s+").length);
                ps.setString(4, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(p[1].getBytes(StandardCharsets.UTF_8))));
                ps.setString(5, p[1]);
                ps.setObject(6, card);
                ps.executeUpdate();
            }
            at += p[1].length() + 1;
        }
        int span = TITLE.length() + 1 + sentence.indexOf(value.startsWith("12") ? "12m" : "10m");
        exec(c, "INSERT INTO facts (card_id, tier, ordinal, kind, subject_iri, concept_iri, op, value, value_text, currency, span_ref, extractor) VALUES ('" + card
                + "', 1, 0, 'LIMIT', 'urn:desk:fx', 'urn:concept:var', '=', " + value + ", 'EUR " + value + "', 'EUR', 'char=" + span + "," + (span + 3) + "', 't1')");
        exec(c, "INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card + "', 'PUBLISHED', 'test')");
        return card;
    }

    static void exec(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    record Answer(int status, String text, JsonNode body) {
    }

    Answer ask(String who, String volume, String from, String to) throws Exception {
        var r = get("/api/v1/editions/diff").param("volume", volume).param("from", from).param("to", to).header("Authorization",
                "Bearer " + Tokens.mint(who, List.of(), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8)));
        var response = mvc.perform(r).andReturn().getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        return new Answer(response.getStatus(), text, text.isBlank() ? null : json.readTree(text));
    }

    /** The answer once it is no longer pending: a 202 is asked again until the worker (or the door itself) has settled the pair. */
    Answer settled(String who, String volume, String from, String to) throws Exception {
        long until = System.nanoTime() + 30_000_000_000L;
        Answer a = ask(who, volume, from, to);
        while (a.status() == 202) {
            assertFalse(a.body().path("jobId").asText().isEmpty(), a.text());
            if (System.nanoTime() > until) {
                throw new AssertionError("timed out waiting for the diff to be worked out");
            }
            Thread.sleep(200);
            a = ask(who, volume, from, to);
        }
        return a;
    }

    long count(String sql) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    void aReaderGetsTheDiffNumbersFirstAndOneAuditLineOfReferences() throws Exception {
        Answer a = settled("rita", V, "1", "2");
        assertEquals(200, a.status(), a.text());
        assertEquals(1, a.body().path("from").asInt());
        assertEquals(2, a.body().path("to").asInt());
        JsonNode first = a.body().path("items").get(0);
        assertEquals("NUMBERS", first.path("section").asText(), a.text());
        assertEquals("CHANGED", first.path("kind").asText());
        assertEquals("12000000", first.path("a").path("value").asText());
        assertEquals("10000000", first.path("b").path("value").asText());
        String detail = jsonOf("SELECT detail::text FROM audit_log WHERE action = 'edition.diff' AND principal_id = 'rita' AND outcome = 'ALLOWED' "
                + "AND detail ->> 'diffSha256' IS NOT NULL ORDER BY audit_id DESC LIMIT 1");
        assertFalse(detail.contains("VaR"), "the audit holds references, never text");
        assertTrue(detail.contains("cardA") && detail.contains("cardB"), detail);
    }

    @Test
    void hiddenMissingAndShreddedAreTheSame404() throws Exception {
        Answer hidden = ask("hana", V, "1", "2");
        Answer missing = ask("rita", V, "1", "9");
        Answer shredded = ask("rita", V, "2", "3");
        Answer nowhere = ask("rita", "cn=Nope," + STACK, "1", "2");
        assertEquals(404, hidden.status(), hidden.text());
        assertEquals(hidden.text(), missing.text(), "an Edition that is not there answers as a Volume the reader may not read");
        assertEquals(hidden.text(), shredded.text(), "a shredded Edition answers as a Volume the reader may not read");
        assertEquals(404, missing.status());
        assertEquals(404, shredded.status());
        assertEquals("There is no volume " + V + ".", hidden.body().path("detail").asText(), hidden.text());
        assertEquals(404, nowhere.status());
        assertEquals("There is no volume cn=Nope," + STACK + ".", nowhere.body().path("detail").asText());
        assertTrue(count("SELECT count(*) FROM audit_log WHERE action = 'edition.diff' AND principal_id = 'hana' AND outcome = 'DENIED' AND detail IS NULL") >= 1);
    }

    @Test
    void anAgentComparesOnlyWhereThePersonBehindItCould() throws Exception {
        Answer bot = settled("bot", V, "1", "2");
        assertEquals(200, bot.status(), bot.text());
        assertEquals("NUMBERS", bot.body().path("items").get(0).path("section").asText());
        assertTrue(count("SELECT count(*) FROM audit_log WHERE action = 'edition.diff' AND principal_id = 'bot' AND on_behalf_of = 'rita' AND outcome = 'ALLOWED'") >= 1);

        Answer hbot = ask("hbot", V, "1", "2");
        Answer hana = ask("hana", V, "1", "2");
        assertEquals(404, hbot.status(), hbot.text());
        assertEquals(hana.text(), hbot.text(), "the agent's role reaches V, its person's does not: the same 404");
    }

    @Test
    void aBadSideIsOneSentence() throws Exception {
        Answer a = ask("rita", V, "first", "2");
        assertEquals(400, a.status(), a.text());
        assertEquals("from is an Edition number or an instant, such as 2026-03-01T00:00:00Z.", a.body().path("detail").asText());
    }

    String jsonOf(String sql) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next(), "no line for " + sql);
            return rs.getString(1);
        }
    }
}
