// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * Tier 3 end to end, against the stub provider only (no network): the policy doors (widening waits for a second person, narrowing applies
 * at once, an MNPI lock holds), the on-demand door (404 for a hidden Edition, 403 without llm.use, 409 while off, 429 with Retry-After when
 * a budget is spent), what a run writes (tier 3 extractions and facts, the slice urn:kg:tier3/&lt;cardId&gt;, the evidence), a re-run that
 * replays and writes nothing, the after-publish queue, and a shred that erases the calls with the rest.
 */
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class Tier3ServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-tier3";
    static final String RISK = "ou=Risk,o=Bank", CREDIT = "ou=Credit," + RISK, QUEUED = "ou=Queued," + RISK, TIGHT = "ou=Tight," + RISK,
            MNPI = "ou=Mnpi,o=Bank", DEALS = "ou=Deals," + MNPI, HIDDEN = "ou=Hidden,o=Bank", HSTACK = "ou=Vault," + HIDDEN;
    static final String DOC = "# Facility\n\nThe facility is capped at EUR 5,000,000 for the borrower.\n\nThe arrangement fee is USD 12,500.\n";
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;

    @Autowired
    MockMvc mvc;
    @Autowired
    PgEditionKeys editionKeys;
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
        name = "suci_t3_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
            dir.add(CallNumber.parse(MNPI), NodeType.WING, "Mnpi");
            dir.add(CallNumber.parse(HIDDEN), NodeType.WING, "Hidden");
            for (String s : List.of(CREDIT, QUEUED, TIGHT, DEALS, HSTACK)) {
                dir.add(CallNumber.parse(s), NodeType.STACK, s.substring(3, s.indexOf(',')));
            }
            for (String[] v : List.of(new String[] {CREDIT, "Facility"}, new String[] {CREDIT, "Shred"}, new String[] {QUEUED, "Later"},
                    new String[] {TIGHT, "Small"}, new String[] {DEALS, "Merger"}, new String[] {HSTACK, "Secret"})) {
                dir.add(CallNumber.parse(volume(v[0], v[1])), NodeType.VOLUME, v[1]);
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"cur", "curator", "o=Bank"}, new String[] {"mgr", "admin", "o=Bank"},
                    new String[] {"rdr", "reader", RISK}, new String[] {"cleo", "compliance-officer", null}, new String[] {"out", "curator", MNPI})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                ac.assignRole(p[0], p[1], p[2] == null ? null : CallNumber.parse(p[2]), before, "setup");
            }
            ac.assignRole("cur", "curator", CallNumber.parse(HIDDEN), before, "setup");
        }
        registry.add("suci.node.id", () -> "tier3-1");
        registry.add("suci.node.address", () -> "http://localhost:19497");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-t3-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.dock.poll-millis", () -> "200");
        registry.add("suci.llm.providers", () -> "local-stub");
        registry.add("suci.llm.provider.local-stub.kind", () -> "stub");
        registry.add("suci.llm.provider.local-stub.model", () -> "stub-model");
        registry.add("suci.llm.provider.local-stub.residency", () -> "local");
        registry.add("suci.llm.provider.local-stub.max-tokens", () -> "256");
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
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    List<String> sql(String query) throws Exception {
        java.util.Properties props = new java.util.Properties();
        props.setProperty("user", user);
        props.setProperty("password", pw);
        props.setProperty("currentSchema", "suci");
        try (Connection c = DriverManager.getConnection(url, props); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(query)) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        }
    }

    String one(String query) throws Exception {
        List<String> r = sql(query);
        return r.isEmpty() ? null : r.getFirst();
    }

    /** Publishes DOC (or {@code text}) to a Volume and waits until it is published; its card id. */
    String publish(String volume, String text) throws Exception {
        JsonNode a = json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", volume).header("Authorization", bearer("cur"))
                .contentType(MediaType.parseMediaType("text/markdown")).content(text.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String acq = a.path("acquisition").path("acquisitionId").asText();
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            JsonNode s = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + acq).header("Authorization", bearer("cur"))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            String state = s.get("state").asText();
            if (!"RUNNING".equals(state)) {
                assertEquals("DONE", state, s.path("error").asText());
                return a.get("cardId").asText();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("acquisition " + acq + " did not finish");
    }

    ResultActions setPolicy(String who, String node, boolean enabled, boolean queue, boolean locked) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("node", node);
        body.put("enabled", enabled);
        body.put("maxResidency", "local");
        body.put("locked", locked);
        body.put("queueAfterPublish", queue);
        body.put("reason", "Tier 3 for the test");
        return mvc.perform(put("/api/v1/llm/policies").header("Authorization", bearer(who)).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    void approve(String changeId) throws Exception {
        JsonNode done = json.readTree(mvc.perform(post("/api/v1/admin/changes/" + changeId + "/approve").header("Authorization", bearer("cleo"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"approved in the test\"}")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertEquals("APPLIED", done.path("state").asText(), done.toString());
    }

    /** Turns Tier 3 on at a node through the maker-checker door. */
    void turnOn(String node, boolean queue) throws Exception {
        JsonNode r = json.readTree(setPolicy("mgr", node, true, queue, false).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString());
        assertEquals("PROPOSED", r.get("state").asText(), "widening waits for a second person");
        approve(r.get("changeId").asText());
    }

    ResultActions extract3(String who, String card) throws Exception {
        return mvc.perform(post("/api/v1/editions/" + card + "/extract3").header("Authorization", bearer(who)));
    }

    @Test
    void onDemandRunWritesOneGenerationAndReplaysTheNext() throws Exception {
        String card = publish(volume(CREDIT, "Facility"), DOC);
        extract3("cur", card).andExpect(status().isConflict());           // off by default
        turnOn(CREDIT, false);

        extract3("rdr", card).andExpect(status().isForbidden());          // reads it, but has no llm.use
        extract3("out", card).andExpect(status().isNotFound());           // cannot read it: as if it did not exist
        extract3("out", UUID.randomUUID().toString()).andExpect(status().isNotFound());

        JsonNode r = json.readTree(extract3("cur", card).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals(2, r.get("items").asInt(), r.toString());
        assertTrue(r.get("written").asBoolean());
        assertEquals(1, r.get("generation").asInt());
        assertEquals(List.of("AMOUNT|5000000|EUR 5,000,000|EUR", "AMOUNT|12500|USD 12,500|USD"), spans(card), "grounded spans, as the document has them");
        assertEquals("2", one("SELECT count(*) FROM extractions WHERE card_id = '" + card + "' AND tier = 3 AND kind = 'FACT'"));
        String extractor = one("SELECT extractor FROM facts WHERE card_id = '" + card + "' AND tier = 3 LIMIT 1");
        assertEquals("OK|local|local-stub", one("SELECT status || '|' || residency || '|' || provider FROM llm_calls WHERE call_id::text = '" + extractor + "'"),
                "a facts row names the call that produced it");
        assertEquals(card, one("SELECT card_id FROM rdf_graphs WHERE iri = 'urn:kg:tier3/" + card + "' AND dropped_at IS NULL"),
                "the slice is the card's");
        assertEquals("ALLOWED", one("SELECT outcome FROM audit_log WHERE action = 'llm.extract3' AND principal_id = 'cur' ORDER BY audit_id DESC LIMIT 1"));

        JsonNode again = json.readTree(extract3("cur", card).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals(again.get("calls").asInt(), again.get("replayed").asInt(), "a re-run replays every answer from the record");
        assertFalse(again.get("written").asBoolean(), "and adds nothing: its generation is already written");
        assertEquals("2", one("SELECT count(*) FROM facts WHERE card_id = '" + card + "' AND tier = 3"));
        String details = String.join(" ", sql("SELECT coalesce(target, '') || ' ' || outcome FROM audit_log WHERE action = 'llm.extract3'"));
        assertFalse(details.contains("5,000,000"), "the audit log never quotes a passage");
    }

    /** The facts of a card as kind|value|span text|currency, the span read back from the document's text. */
    List<String> spans(String card) throws Exception {
        List<String> out = new ArrayList<>();
        for (String row : sql("SELECT kind || '|' || value || '|' || span_ref || '|' || currency FROM facts WHERE card_id = '" + card + "' AND tier = 3 ORDER BY ordinal")) {
            String[] f = row.split("\\|");
            String[] ab = f[2].substring("char=".length()).split(",");
            out.add(f[0] + "|" + f[1] + "|" + DOC.substring(Integer.parseInt(ab[0]), Integer.parseInt(ab[1])) + "|" + f[3]);
        }
        return out;
    }

    @Test
    void narrowingAppliesAtOnceAndTheMnpiLockHolds() throws Exception {
        JsonNode locked = json.readTree(setPolicy("mgr", MNPI, false, false, true).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals("APPLIED", locked.get("state").asText(), "locking narrows: no second person needed");
        JsonNode p = json.readTree(setPolicy("mgr", DEALS, true, false, false).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/admin/changes/" + p.get("changeId").asText() + "/approve").header("Authorization", bearer("cleo"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"no\"}")).andExpect(status().is4xxClientError());
        JsonNode at = json.readTree(mvc.perform(get("/api/v1/llm/policy").param("node", DEALS).header("Authorization", bearer("mgr")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertFalse(at.get("enabled").asBoolean(), "the lock above wins");
        assertEquals(MNPI, at.get("lockedAt").asText());
        mvc.perform(get("/api/v1/llm/policy").param("node", HSTACK).header("Authorization", bearer("rdr"))).andExpect(status().isNotFound());
        setPolicy("rdr", RISK, false, false, false).andExpect(status().isForbidden());
        setPolicy("out", HSTACK, false, false, false).andExpect(status().isNotFound());
    }

    @Test
    void aSpentBudgetAnswers429WithRetryAfter() throws Exception {
        String card = publish(volume(TIGHT, "Small"), DOC);
        turnOn(TIGHT, false);
        JsonNode b = json.readTree(mvc.perform(put("/api/v1/llm/budgets").header("Authorization", bearer("mgr")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"node\":\"" + TIGHT + "\",\"period\":\"DAY\",\"maxTokens\":100,\"reason\":\"tiny\"}")).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString());
        approve(b.get("changeId").asText());
        var res = extract3("cur", card).andExpect(status().isTooManyRequests()).andReturn().getResponse();
        assertTrue(Long.parseLong(res.getHeader("Retry-After")) > 0);
        assertTrue(json.readTree(res.getContentAsString()).get("retryAt").asText().endsWith("T00:00:00Z"), res.getContentAsString());
        assertEquals("DENIED", one("SELECT outcome FROM audit_log WHERE action = 'llm.extract3' ORDER BY audit_id DESC LIMIT 1"));
        JsonNode list = json.readTree(mvc.perform(get("/api/v1/llm/budgets").param("node", volume(TIGHT, "Small")).header("Authorization", bearer("mgr")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals(100, list.get("budgets").get(0).get("maxTokens").asInt());
        assertEquals(0, list.get("budgets").get(0).get("usedTokens").asInt(), "nothing was spent on the refusal");
    }

    @Test
    void theAfterPublishQueueRunsWhereThePolicyAsksAndShreddingErasesTheCalls() throws Exception {
        turnOn(QUEUED, true);
        String card = publish(volume(QUEUED, "Later"), DOC);
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(120);
        while (!"2".equals(one("SELECT count(*) FROM facts WHERE card_id = '" + card + "' AND tier = 3")) && System.nanoTime() < until) {
            Thread.sleep(200);
        }
        assertEquals("2", one("SELECT count(*) FROM facts WHERE card_id = '" + card + "' AND tier = 3"), "the extract3 job ran after publication");
        assertEquals("suci-dock", one("SELECT DISTINCT principal FROM llm_calls WHERE card_id = '" + card + "'"), "charged to the subtree, not a person");
        assertEquals("ENVELOPE|false|true", one("SELECT c.protection || '|' || (l.prompt_text IS NOT NULL) || '|' || (l.prompt_enc IS NOT NULL) FROM llm_calls l "
                + "JOIN catalog_cards c USING (card_id) WHERE l.card_id = '" + card + "' LIMIT 1"), "an ENVELOPE Edition's evidence is sealed");

        String key = one("SELECT key_id FROM catalog_cards WHERE card_id = '" + card + "'");
        com.ash.suci.app.ShredApproval.destroy(editionKeys, shredDs, key, "key-custodian");
        assertEquals("0", one("SELECT count(*) FROM llm_calls WHERE card_id = '" + card + "'"), "shredding deletes the Edition's calls");
        assertEquals("0", one("SELECT count(*) FROM facts WHERE card_id = '" + card + "'"));
        assertEquals("0", one("SELECT count(*) FROM extractions WHERE card_id = '" + card + "' AND tier = 3"));
        assertEquals(card, one("SELECT card_id FROM rdf_graphs WHERE iri = 'urn:kg:tier3/" + card + "' AND dropped_at IS NOT NULL"), "the slice is dropped");
        assertEquals("0", one("SELECT count(*) FROM graph_outbox WHERE graph_iri = 'urn:kg:tier3/" + card + "' AND octet_length(body) > 0 AND kind <> 'DROP_GRAPH'"));
        extract3("cur", card).andExpect(status().isGone());
    }
}
