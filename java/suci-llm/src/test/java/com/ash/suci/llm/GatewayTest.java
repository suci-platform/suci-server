// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.llm.LlmGateway.Request;
import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.LlmGateway.Result;
import com.ash.suci.llm.LlmGateway.Status;
import com.ash.suci.llm.provider.StubProvider;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.ProviderException;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.llm.store.LlmBudgets;
import com.ash.suci.llm.store.LlmPolicies;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The gateway against PostgreSQL and stub providers only (no network): off by default, the nearest policy, the MNPI lock, residency (zero
 * bytes to a provider a subtree may not use), redaction, ENVELOPE evidence, the replay cache per Edition, budgets and their 429 time, and
 * provider failures.
 */
class GatewayTest {

    static LlmTestDb db;
    static final ObjectMapper JSON = new ObjectMapper();
    static final String PASSAGE = "The facility is capped at EUR 5,000,000 for Müller GmbH (LEI 529900T8BM49AURSDO55); the fee is USD 1200.";

    @BeforeAll
    static void up() throws Exception {
        db = LlmTestDb.create();
    }

    @AfterAll
    static void down() throws Exception {
        if (db != null) {
            db.close();
        }
    }

    /** A gateway over named stub providers, in that order of preference. */
    static Gateway gateway(javax.sql.DataSource ds, Map<String, String> extra, StubProvider... stubs) {
        Map<String, String> p = new HashMap<>();
        StringBuilder names = new StringBuilder();
        Map<String, StubProvider> byName = new HashMap<>();
        for (StubProvider s : stubs) {
            names.append(names.isEmpty() ? "" : ",").append(s.info().name());
            p.put("suci.llm.provider." + s.info().name() + ".kind", "stub");
            p.put("suci.llm.provider." + s.info().name() + ".model", "stub-model");
            p.put("suci.llm.provider." + s.info().name() + ".residency", s.info().residency().wire());
            p.put("suci.llm.provider." + s.info().name() + ".max-tokens", "256");
            byName.put(s.info().name(), s);
        }
        p.put("suci.llm.providers", names.toString());
        p.putAll(extra);
        LlmSettings settings = LlmSettings.from(p::get);
        Gateway g = new Gateway(ds, settings, Gateway.routes(settings, c -> byName.get(c.name()), d -> { }));
        g.prompts().ensure(Prompt.FACTS, Prompt.FACTS_TEMPLATE, Prompt.FACTS_SCHEMA, "test");
        return g;
    }

    static void policy(CallNumber node, boolean on, Residency r, boolean locked) {
        Jdbc.tx(db.ds, c -> {
            LlmPolicies.set(c, node, new LlmPolicies.Policy(on, r, locked, false), "test", null);
            return null;
        });
    }

    static Request request(UUID card, CallNumber at, String passage) {
        return new Request(card, at, "tester", Prompt.FACTS, passage, Prompt.FACTS_SCHEMA);
    }

    @Test
    void offByDefaultAndNothingIsSent() throws Exception {
        CallNumber wing = CallNumber.parse("ou=Quiet,o=Bank");
        new com.ash.suci.persistence.PgDirectory(db.ds).add(wing, com.ash.suci.core.directory.NodeType.WING, "Quiet");
        UUID card = db.card(wing);
        StubProvider local = new StubProvider("local", Residency.LOCAL);
        Gateway g = gateway(db.ds, Map.of(), local);
        assertFalse(g.enabledFor(db.volumeOf(card)));
        Result r = g.extract(request(card, db.volumeOf(card), PASSAGE));
        assertEquals(Status.POLICY, r.status());
        assertEquals(0, local.bytesReceived(), "no policy: not a byte leaves");
        assertEquals("POLICY", db.one("SELECT status FROM llm_calls WHERE call_id = '" + r.callId() + "'"));
        assertNull(db.one("SELECT prompt_text FROM llm_calls WHERE call_id = '" + r.callId() + "'"), "a refusal stores no text");
    }

    @Test
    void localOnlySubtreeSendsZeroBytesFurther() throws Exception {
        CallNumber wing = CallNumber.parse("ou=Local,o=Bank");
        new com.ash.suci.persistence.PgDirectory(db.ds).add(wing, com.ash.suci.core.directory.NodeType.WING, "Local");
        policy(wing, true, Residency.LOCAL, false);
        UUID card = db.card(wing);
        StubProvider cloud = new StubProvider("cloud", Residency.BANK_CLOUD);
        StubProvider outside = new StubProvider("outside", Residency.EXTERNAL);
        Gateway onlyFar = gateway(db.ds, Map.of(), cloud, outside);
        Result r = onlyFar.extract(request(card, db.volumeOf(card), PASSAGE));
        assertEquals(Status.POLICY, r.status(), "no provider near enough");
        assertEquals(0, cloud.bytesReceived() + outside.bytesReceived(), "zero bytes leave a subtree set to local");

        StubProvider local = new StubProvider("local", Residency.LOCAL);
        Gateway g = gateway(db.ds, Map.of(), cloud, outside, local);
        Result ok = g.extract(request(card, db.volumeOf(card), PASSAGE));
        assertEquals(Status.OK, ok.status());
        assertEquals(0, cloud.bytesReceived() + outside.bytesReceived(), "the preferred far providers are skipped, not tried");
        assertTrue(local.bytesReceived() > 0);
        JsonNode items = JSON.readTree(ok.outputJson()).get("items");
        assertEquals(2, items.size(), ok.outputJson());
        assertEquals("EUR 5,000,000", items.get(0).get("span").asText());
        assertEquals(PASSAGE.indexOf("EUR 5,000,000"), items.get(0).get("start").asInt());
        assertEquals("local", db.one("SELECT residency FROM llm_calls WHERE call_id = '" + ok.callId() + "'"));
        assertNotNull(db.one("SELECT prompt_text FROM llm_calls WHERE call_id = '" + ok.callId() + "'"), "protection NONE keeps the text as the Edition is kept");
        assertEquals("{\"seed\": 0, \"maxTokens\": 256, \"temperature\": 0}", db.one("SELECT params::text FROM llm_calls WHERE call_id = '" + ok.callId() + "'"));
    }

    @Test
    void mnpiLockCannotBeOverriddenBelow() throws Exception {
        policy(LlmTestDb.MNPI, false, Residency.LOCAL, true);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> policy(LlmTestDb.DEALS, true, Residency.LOCAL, false));
        assertTrue(e.getMessage().contains("locked off"), e.getMessage());
        // even a row written behind the store's back does not turn it on: the lock wins over the nearest policy
        db.exec("INSERT INTO llm_policies (scope_path, enabled, max_residency, set_by) VALUES ('" + LlmTestDb.DEALS.ltree() + "', true, 'local', 'raw')");
        UUID card = db.card(LlmTestDb.DEALS);
        StubProvider local = new StubProvider("local", Residency.LOCAL);
        Gateway g = gateway(db.ds, Map.of(), local);
        assertFalse(g.enabledFor(db.volumeOf(card)));
        assertEquals(Status.POLICY, g.extract(request(card, db.volumeOf(card), PASSAGE)).status());
        assertEquals(0, local.bytesReceived());
    }

    @Test
    void wideningIsToldApartFromNarrowing() {
        LlmPolicies.Effective off = new LlmPolicies.Effective(LlmPolicies.Policy.OFF, java.util.Optional.empty(), java.util.Optional.empty());
        LlmPolicies.Policy onLocal = new LlmPolicies.Policy(true, Residency.LOCAL, false, false);
        LlmPolicies.Effective localNow = new LlmPolicies.Effective(onLocal, java.util.Optional.of("x"), java.util.Optional.empty());
        assertTrue(LlmPolicies.widens(off, java.util.Optional.empty(), onLocal), "turning on widens");
        assertTrue(LlmPolicies.widens(localNow, java.util.Optional.of(onLocal), new LlmPolicies.Policy(true, Residency.BANK_CLOUD, false, false)));
        assertTrue(LlmPolicies.widens(localNow, java.util.Optional.of(onLocal), new LlmPolicies.Policy(true, Residency.LOCAL, false, true)), "queue on");
        assertFalse(LlmPolicies.widens(localNow, java.util.Optional.of(onLocal), LlmPolicies.Policy.OFF), "turning off narrows");
        assertFalse(LlmPolicies.widens(localNow, java.util.Optional.of(onLocal), new LlmPolicies.Policy(false, Residency.LOCAL, true, false)), "locking narrows");
        LlmPolicies.Policy locked = new LlmPolicies.Policy(false, Residency.LOCAL, true, false);
        assertTrue(LlmPolicies.widens(off, java.util.Optional.of(locked), LlmPolicies.Policy.OFF), "lifting a lock widens");
    }

    @Test
    void redactionForProvidersThatAreNotLocal() throws Exception {
        CallNumber wing = CallNumber.parse("ou=Cloud,o=Bank");
        new com.ash.suci.persistence.PgDirectory(db.ds).add(wing, com.ash.suci.core.directory.NodeType.WING, "Cloud");
        policy(wing, true, Residency.BANK_CLOUD, false);
        UUID card = db.card(wing);
        AtomicReference<String> seen = new AtomicReference<>();
        // a model that quotes the redacted sentence around the amount, placeholder and all
        StubProvider cloud = new StubProvider("cloud", Residency.BANK_CLOUD, req -> {
            seen.set(req.user());
            int a = req.user().indexOf("EUR 5,000,000 for ");
            int e = req.user().indexOf(')', a) + 1;
            return new Completion("{\"items\":[{\"kind\":\"AMOUNT\",\"span\":" + JSON.getNodeFactory().textNode(req.user().substring(a, e)).toString()
                    + ",\"value\":\"5,000,000\",\"currency\":\"EUR\"}]}", 10, 10, null, false);
        });
        Gateway g = gateway(db.ds, Map.of(), cloud);
        Request req = new Request(card, db.volumeOf(card), "tester", Prompt.FACTS, PASSAGE, Prompt.FACTS_SCHEMA, null,
                List.of("529900T8BM49AURSDO55", "Müller"), 1);
        Result r = g.extract(req);
        assertEquals(Status.OK, r.status(), r.reason());
        assertFalse(seen.get().contains("Müller") || seen.get().contains("529900T8BM49AURSDO55"), "the provider never sees the sensitive texts");
        assertTrue(seen.get().contains("⟦E1⟧") && seen.get().contains("⟦E2⟧"), seen.get());
        JsonNode item = JSON.readTree(r.outputJson()).get("items").get(0);
        assertEquals("EUR 5,000,000 for Müller GmbH (LEI 529900T8BM49AURSDO55)", item.get("span").asText(), "placeholders are put back before grounding");
        String stored = db.one("SELECT prompt_text FROM llm_calls WHERE call_id = '" + r.callId() + "'");
        assertFalse(stored.contains("Müller"), "the evidence is what was sent: redacted");
    }

    @Test
    void envelopeEditionsAreSealedLocalOnlyAndHashedUnderTheKey() throws Exception {
        CallNumber wing = CallNumber.parse("ou=Sealed,o=Bank");
        new com.ash.suci.persistence.PgDirectory(db.ds).add(wing, com.ash.suci.core.directory.NodeType.WING, "Sealed");
        policy(wing, true, Residency.EXTERNAL, false);
        UUID card = db.card(wing);
        StubProvider outside = new StubProvider("outside", Residency.EXTERNAL);
        StubProvider local = new StubProvider("local", Residency.LOCAL);
        Gateway g = gateway(db.ds, Map.of(), outside, local);
        byte[] key = Envelope.newKey();
        Request req = new Request(card, db.volumeOf(card), "tester", Prompt.FACTS, PASSAGE, Prompt.FACTS_SCHEMA, Sealer.of(key), List.of(), 1);
        Result r = g.extract(req);
        assertEquals(Status.OK, r.status());
        assertEquals(0, outside.bytesReceived(), "an ENVELOPE Edition goes to local providers only, whatever the policy allows");
        List<String> row = List.of(db.one("SELECT coalesce(prompt_text, 'none') || '|' || coalesce(response_text, 'none') || '|' || (prompt_enc IS NOT NULL) "
                + "|| '|' || (response_enc IS NOT NULL) || '|' || request_sha256 FROM llm_calls WHERE call_id = '" + r.callId() + "'").split("\\|"));
        assertEquals(List.of("none", "none", "true", "true"), row.subList(0, 4), "texts only sealed");
        String sealedPrompt = new String(Sealer.of(key).open(bytes("prompt_enc", r.callId()), Gateway.aad("prompt", r.callId())),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(sealedPrompt.contains("EUR 5,000,000"), "the sealed prompt opens with the Edition key");
        Request again = new Request(card, db.volumeOf(card), "tester", Prompt.FACTS, PASSAGE, Prompt.FACTS_SCHEMA, Sealer.of(Envelope.newKey()), List.of(), 1);
        Result other = g.extract(again);
        assertNotEquals(row.get(4), db.one("SELECT request_sha256 FROM llm_calls WHERE call_id = '" + other.callId() + "'"),
                "the request hash is an HMAC under the key: the same passage under another key hashes differently");
        assertFalse(other.replayed(), "and so it is not the same cache entry either");
        assertEquals(Status.OK, g.extract(req).status());
        assertTrue(g.extract(req).replayed(), "the same key replays, and opens the sealed answer");
    }

    private static byte[] bytes(String column, UUID call) throws Exception {
        try (var c = db.ds.getConnection(); var st = c.createStatement(); var rs = st.executeQuery("SELECT " + column + " FROM llm_calls WHERE call_id = '" + call + "'")) {
            rs.next();
            return rs.getBytes(1);
        }
    }

    @Test
    void reRunReplaysFromTheCacheOfThisEditionOnly() throws Exception {
        CallNumber wing = CallNumber.parse("ou=Replay,o=Bank");
        new com.ash.suci.persistence.PgDirectory(db.ds).add(wing, com.ash.suci.core.directory.NodeType.WING, "Replay");
        policy(wing, true, Residency.LOCAL, false);
        UUID card = db.card(wing), other = db.card(wing);
        StubProvider local = new StubProvider("local", Residency.LOCAL);
        Gateway g = gateway(db.ds, Map.of(), local);
        Result first = g.extract(request(card, db.volumeOf(card), PASSAGE));
        Result second = g.extract(new Request(card, db.volumeOf(card), "tester", Prompt.FACTS, PASSAGE, Prompt.FACTS_SCHEMA, null, List.of(), 2));
        assertEquals(1, local.calls(), "a re-run replays the recorded answer");
        assertTrue(second.replayed());
        assertEquals(1, second.generation(), "a replay keeps the generation it was recorded in");
        assertEquals(first.outputJson(), second.outputJson());
        assertEquals(first.callId().toString(), db.one("SELECT replayed_from FROM llm_calls WHERE call_id = '" + second.callId() + "'"));
        Result elsewhere = g.extract(request(other, db.volumeOf(other), PASSAGE));
        assertFalse(elsewhere.replayed(), "nothing is replayed across Editions");
        assertEquals(2, local.calls());
        assertEquals(2, g.calls().nextGeneration(card), "the next run is the second generation");
    }

    @Test
    void anExhaustedBudgetAnswersWithItsResetTime() throws Exception {
        CallNumber wing = CallNumber.parse("ou=Budget,o=Bank");
        new com.ash.suci.persistence.PgDirectory(db.ds).add(wing, com.ash.suci.core.directory.NodeType.WING, "Budget");
        policy(wing, true, Residency.LOCAL, false);
        Jdbc.tx(db.ds, c -> {
            LlmBudgets.set(c, wing, "DAY", 8_000L, null, null, false, "test", null);
            LlmBudgets.set(c, wing, "MONTH", 1_000_000L, null, null, false, "test", null);
            return null;
        });
        StubProvider local = new StubProvider("local", Residency.LOCAL);
        Gateway g = gateway(db.ds, Map.of(), local);
        int ok = 0;
        Result last = null;
        for (int i = 0; i < 30; i++) {
            UUID card = db.card(wing);
            last = g.extract(request(card, db.volumeOf(card), PASSAGE + " #" + i));
            if (last.status() == Status.OK) {
                ok++;
            } else {
                break;
            }
        }
        assertTrue(ok >= 1, "the first call fits");
        assertEquals(Status.OVER_BUDGET, last.status());
        Instant reset = last.retryAt().orElseThrow();
        assertEquals(java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant(), reset,
                "the tightest budget (the day's) resets at midnight UTC");
        assertEquals(ok, local.calls(), "no network call is made without a reservation");
        assertEquals("0", db.one("SELECT sum(u.reserved_tokens) FROM llm_budget_usage u JOIN llm_budgets b USING (budget_id) WHERE b.scope_path = '"
                + wing.ltree() + "'"), "every reservation was settled");
    }

    @Test
    void providerFailuresAreRecordedAndReleaseTheirReservation() throws Exception {
        CallNumber wing = CallNumber.parse("ou=Failing,o=Bank");
        new com.ash.suci.persistence.PgDirectory(db.ds).add(wing, com.ash.suci.core.directory.NodeType.WING, "Failing");
        policy(wing, true, Residency.LOCAL, false);
        Jdbc.tx(db.ds, c -> {
            LlmBudgets.set(c, wing, "DAY", 1_000_000L, null, null, false, "test", null);
            return null;
        });
        StubProvider down = new StubProvider("down", Residency.LOCAL, req -> {
            throw new ProviderException(ProviderException.Kind.TIMEOUT, "The provider down did not answer in time.");
        });
        Gateway g = gateway(db.ds, Map.of("suci.llm.attempts", "3"), down);
        UUID card = db.card(wing);
        Result r = g.extract(request(card, db.volumeOf(card), PASSAGE));
        assertEquals(Status.TIMEOUT, r.status());
        assertEquals(3, down.calls(), "three tries");
        assertEquals("3", db.one("SELECT attempt FROM llm_calls WHERE call_id = '" + r.callId() + "'"));
        String budget = db.one("SELECT budget_id FROM llm_budgets WHERE scope_path = '" + wing.ltree() + "' AND tx_to IS NULL");
        assertEquals("0|0", db.one("SELECT reserved_tokens || '|' || used_tokens FROM llm_budget_usage WHERE budget_id = '" + budget + "'"));
        assertEquals("RELEASE", db.one("SELECT kind FROM llm_ledger WHERE budget_id = '" + budget + "' ORDER BY entry_id DESC LIMIT 1"));

        StubProvider refusing = new StubProvider("refusing", Residency.LOCAL, req -> new Completion("", 5, 0, null, true));
        Result refused = gateway(db.ds, Map.of(), refusing).extract(request(card, db.volumeOf(card), PASSAGE));
        assertEquals(Status.POLICY, refused.status(), "a model's refusal is recorded as POLICY");
    }

    @Test
    void theSweeperGivesBackExpiredReservations() throws Exception {
        CallNumber wing = CallNumber.parse("ou=Sweep,o=Bank");
        new com.ash.suci.persistence.PgDirectory(db.ds).add(wing, com.ash.suci.core.directory.NodeType.WING, "Sweep");
        Jdbc.tx(db.ds, c -> {
            LlmBudgets.set(c, wing, "DAY", 1_000L, null, null, false, "test", null);
            return null;
        });
        LlmBudgets b = new LlmBudgets(db.ds);
        LlmBudgets.Reservation r = b.reserve(wing, 600, null, null, java.time.Duration.ofMillis(1));
        assertTrue(r.granted());
        assertFalse(b.reserve(wing, 600, null, null, java.time.Duration.ofMinutes(5)).granted(), "the first holds 600 of 1000");
        Thread.sleep(20);
        assertTrue(b.sweep() >= 1);
        assertFalse(b.settle(r.reservationId().get(), 600, null, null), "a swept reservation is not settled again");
        assertTrue(b.reserve(wing, 600, null, null, java.time.Duration.ofMinutes(5)).granted(), "what the sweeper gave back is available");
    }
}
