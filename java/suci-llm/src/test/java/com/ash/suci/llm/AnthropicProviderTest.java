// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.llm.provider.AnthropicProvider;
import com.ash.suci.llm.provider.HostedRoute;
import com.ash.suci.llm.provider.Resilient;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.ProviderException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The Anthropic Messages adapter (S15 §4) against {@link FakeMessagesServer} on a loopback port: the one request it sends, Retry-After on 429
 * and 529, a refusal and a changed model, error bodies and the key nowhere, a 307 not followed, and the start-up refusals. No network.
 */
class AnthropicProviderTest {

    static final String MODEL = "claude-sonnet-4-6";
    static final String KEY = "sk-ant-test-0123456789-never-shown";

    /** An anthropic provider at {@code url}, residency bank-cloud, with {@code extra} settings. */
    static LlmSettings.Provider provider(String url, Map<String, String> extra) {
        Map<String, String> p = new HashMap<>();
        p.put("suci.llm.providers", "claude");
        p.put("suci.llm.provider.claude.kind", "anthropic");
        p.put("suci.llm.provider.claude.residency", "bank-cloud");
        p.put("suci.llm.provider.claude.base-url", url);
        p.put("suci.llm.provider.claude.model", MODEL);
        p.put("suci.llm.provider.claude.max-tokens", "512");
        p.putAll(extra);
        return LlmSettings.from(p::get).providers().getFirst();
    }

    /** The provider with its key given as {@code api-key} in the launch settings (secrets.ini or the environment). */
    static AnthropicProvider withKey(LlmSettings.Provider p, Duration request) {
        Map<String, String> launch = Map.of("suci.llm.provider." + p.name() + ".api-key", KEY);
        return new AnthropicProvider(p, HostedRoute.settings(p, launch::get), Duration.ofSeconds(2), request);
    }

    static CompletionRequest request() {
        return new CompletionRequest("system text", "user text", "tier3", Prompt.FACTS_SCHEMA, 0.0, null, 4096);
    }

    @Test
    void sendsOnePinnedRequestWithTheSchemaAndNothingElse() throws Exception {
        try (FakeMessagesServer fake = FakeMessagesServer.scripted(FakeMessagesServer.message(MODEL, "{\"items\":[]}", "end_turn", 120, 7))) {
            AnthropicProvider p = withKey(provider(fake.url(), Map.of()), Duration.ofSeconds(2));
            Completion c = p.complete(request());
            assertEquals("{\"items\":[]}", c.text());
            assertEquals(120, c.tokensIn());
            assertEquals(7, c.tokensOut());
            assertFalse(c.refused());

            assertEquals(1, fake.requests.size());
            FakeMessagesServer.Recorded r = fake.requests.peek();
            assertEquals("/v1/messages", r.path(), "the Messages path is the kind's default");
            assertEquals(AnthropicProvider.API_VERSION, r.headers().get("anthropic-version"), "the API version is pinned");
            assertEquals(KEY, r.headers().get("x-api-key"), "the key goes in x-api-key, the kind's default header");
            assertNull(r.headers().get("authorization"));
            JsonNode sent = r.json();
            assertEquals(MODEL, sent.get("model").asText());
            assertEquals(512, sent.get("max_tokens").asInt(), "never more than the provider's own cap");
            assertEquals("system text", sent.get("system").asText());
            assertEquals(1, sent.get("messages").size());
            assertEquals("user", sent.get("messages").get(0).get("role").asText());
            assertEquals("user text", sent.get("messages").get(0).get("content").asText());
            JsonNode format = sent.get("output_config").get("format");
            assertEquals("json_schema", format.get("type").asText());
            assertEquals("object", format.get("schema").get("type").asText());
            for (String absent : List.of("tools", "tool_choice", "stream", "metadata", "temperature", "top_p", "top_k", "seed", "user")) {
                assertFalse(sent.has(absent), "nothing but the protocol's fields: " + absent);
            }
            assertFalse(r.body().contains(KEY), "the key is never in a body");
        }
    }

    @Test
    void bothShippedSchemasGoOnTheWireWithOnlyKeywordsTheProviderTakes() throws Exception {
        for (String schema : List.of(Prompt.FACTS_SCHEMA, Prompt.ANSWER_SCHEMA)) {
            assertFalse(FakeMessagesServer.offList(FakeMessagesServer.JSON.readTree(schema)).isEmpty(), "the gateway's schema has bounds the wire drops");
            try (FakeMessagesServer fake = FakeMessagesServer.strict(FakeMessagesServer.message(MODEL, "{\"items\":[]}", "end_turn", 1, 1))) {
                AnthropicProvider p = withKey(provider(fake.url(), Map.of()), Duration.ofSeconds(2));
                p.complete(new CompletionRequest("system text", "user text", "tier3", schema, 0.0, null, 4096));
                JsonNode sent = fake.requests.peek().json().get("output_config").get("format").get("schema");
                assertEquals(List.of(), FakeMessagesServer.offList(sent), "allow-list only (review B1): " + sent);
            }
        }
    }

    @Test
    void anAnswerCutAtItsTokenLimitOrNotHeldToTheSchemaIsRejectedInOneSentence() throws Exception {
        for (String stop : List.of("max_tokens", "schema_enforcement_failed")) {
            try (FakeMessagesServer fake = FakeMessagesServer.scripted(FakeMessagesServer.message(MODEL, "{\"items\":[", stop, 10, 512))) {
                ProviderException e = assertThrows(ProviderException.class, () -> withKey(provider(fake.url(), Map.of()), Duration.ofSeconds(2))
                        .complete(request()));
                assertEquals(ProviderException.Kind.REJECTED, e.kind(), stop);
                assertEquals(1, e.getMessage().split("\\. ").length, "one sentence: " + e.getMessage());
                if (stop.equals("max_tokens")) {
                    assertTrue(e.getMessage().contains("suci.llm.provider.claude.max-tokens"), e.getMessage());
                }
            }
        }
    }

    @Test
    void theWireSchemaDropsOnlyWhatTheProviderRefuses() throws Exception {
        try (FakeMessagesServer fake = FakeMessagesServer.scripted(FakeMessagesServer.message(MODEL, "{\"items\":[]}", "end_turn", 1, 1))) {
            withKey(provider(fake.url(), Map.of()), Duration.ofSeconds(2)).complete(request());
            JsonNode schema = fake.requests.peek().json().get("output_config").get("format").get("schema");
            String text = schema.toString();
            assertFalse(text.contains("maxItems"), "array bounds beyond minItems 0 or 1 return 400: " + text);
            JsonNode item = schema.get("properties").get("items").get("items");
            assertFalse(item.get("additionalProperties").asBoolean(true), "every object is closed");
            assertTrue(item.get("properties").has("value") && item.get("properties").has("currency"), "property names are kept");
            assertEquals("^[A-Z]{3}$", item.get("properties").get("currency").get("pattern").asText(), "a pattern stays");
            assertEquals(9, item.get("properties").get("kind").get("enum").size(), "an enum stays as it is");
        }
    }

    @Test
    void retriesHonourRetryAfterOn429And529() throws Exception {
        try (FakeMessagesServer fake = FakeMessagesServer.scripted(FakeMessagesServer.status(429, "{\"type\":\"error\"}", "2"),
                FakeMessagesServer.status(529, "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\"}}", "1"),
                FakeMessagesServer.message(MODEL, "{\"items\":[]}", "end_turn", 5, 5))) {
            List<Duration> waits = new ArrayList<>();
            Resilient r = new Resilient(withKey(provider(fake.url(), Map.of()), Duration.ofSeconds(5)), 2, 3, Duration.ofMillis(10), Duration.ofSeconds(5), 5,
                    Duration.ofSeconds(30), waits::add, null);
            Resilient.Answer a = r.call(request());
            assertEquals(3, a.attempts());
            assertEquals(3, fake.requests.size());
            assertTrue(waits.get(0).compareTo(Duration.ofSeconds(2)) >= 0, "429 Retry-After: 2 is honoured: " + waits);
            assertTrue(waits.get(1).compareTo(Duration.ofSeconds(1)) >= 0, "529 (overloaded) is tried again after its Retry-After: " + waits);
        }
        try (FakeMessagesServer fake = FakeMessagesServer.scripted(FakeMessagesServer.status(429, "{}", "600"))) {
            Resilient r = new Resilient(withKey(provider(fake.url(), Map.of()), Duration.ofSeconds(5)), 2, 3, Duration.ofMillis(10), Duration.ofSeconds(5), 5,
                    Duration.ofSeconds(30), d -> { }, null);
            Resilient.Failed f = assertThrows(Resilient.Failed.class, () -> r.call(request()));
            assertEquals(1, fake.requests.size(), "a Retry-After longer than a request may take gives up at once");
            assertEquals(ProviderException.Kind.UNAVAILABLE, f.last().kind());
        }
    }

    @Test
    void aRefusalIsRefusedAndAnotherModelIsRejected() throws Exception {
        try (FakeMessagesServer fake = FakeMessagesServer.scripted(FakeMessagesServer.message(MODEL, "", "refusal", 10, 0))) {
            Completion c = withKey(provider(fake.url(), Map.of()), Duration.ofSeconds(2)).complete(request());
            assertTrue(c.refused(), "stop_reason refusal is the model declining: the gateway records POLICY");
        }
        try (FakeMessagesServer fake = FakeMessagesServer.scripted(FakeMessagesServer.message("claude-sonnet-4-7", "{\"items\":[]}", "end_turn", 1, 1))) {
            ProviderException e = assertThrows(ProviderException.class, () -> withKey(provider(fake.url(), Map.of()), Duration.ofSeconds(2)).complete(request()));
            assertEquals(ProviderException.Kind.REJECTED, e.kind(), "an answer from another model than the pinned one is not used");
        }
    }

    @Test
    void errorBodiesAndTheKeyAreNowhere() throws Exception {
        String echo = "{\"error\":{\"message\":\"you sent: user text with key " + KEY + "\"}}";
        PrintStream out = System.out, err = System.err;
        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        List<String> said = new ArrayList<>();
        try (FakeMessagesServer fake = FakeMessagesServer.scripted(FakeMessagesServer.status(401, echo, null), FakeMessagesServer.status(500, echo, null),
                FakeMessagesServer.status(400, echo, null))) {
            PrintStream capture = new PrintStream(printed, true, StandardCharsets.UTF_8);
            System.setOut(capture);
            System.setErr(capture);
            LlmSettings.Provider cfg = provider(fake.url(), Map.of());
            AnthropicProvider p = withKey(cfg, Duration.ofSeconds(2));
            Resilient r = new Resilient(p, 1, 3, Duration.ofMillis(1), Duration.ofSeconds(5), 5, Duration.ofSeconds(30), d -> { }, null);
            Resilient.Failed unauthorized = assertThrows(Resilient.Failed.class, () -> r.call(request()));
            assertEquals(1, unauthorized.attempts(), "a refused key is never tried in a loop");
            assertEquals(ProviderException.Kind.REJECTED, unauthorized.last().kind());
            said.add(unauthorized.getMessage());
            ProviderException down = assertThrows(ProviderException.class, () -> p.complete(request()));
            said.add(down.getMessage());
            ProviderException bad = assertThrows(ProviderException.class, () -> p.complete(request()));
            said.add(bad.getMessage());
            said.add(String.valueOf(down.getCause()));
            said.add(p.info().toString());
            said.add(cfg.toString());
            said.add(HostedRoute.settings(cfg, Map.of("suci.llm.provider.claude.api-key", KEY)::get).toString());
            said.add(request().toString());
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
        said.add(printed.toString(StandardCharsets.UTF_8));
        for (String s : said) {
            assertFalse(s.contains(KEY), "the key is never shown: " + s);
            assertFalse(s.contains("you sent"), "a provider's error body is never shown: " + s);
        }
        assertEquals("The provider claude refused its key with HTTP 401.", said.get(0), "one sentence, Sūci's own");
    }

    @Test
    void aRedirectIsRefusedAndNothingIsSentToItsAddress() throws Exception {
        try (FakeMessagesServer fake = FakeMessagesServer.answering(r -> null)) {
            FakeMessagesServer.Step to = fake.redirect();
            try (FakeMessagesServer redirecting = FakeMessagesServer.scripted(to)) {
                ProviderException e = assertThrows(ProviderException.class,
                        () -> withKey(provider(redirecting.url(), Map.of()), Duration.ofSeconds(2)).complete(request()));
                assertEquals(ProviderException.Kind.REJECTED, e.kind());
                assertEquals(1, redirecting.requests.size());
                assertTrue(fake.elsewhere.isEmpty() && fake.requests.isEmpty(), "a 307 is never followed");
            }
        }
    }

    @Test
    void aSlowProviderTimesOut() throws Exception {
        try (FakeMessagesServer fake = FakeMessagesServer.scripted(new FakeMessagesServer.Step(200, "{}", Map.of(), 1500))) {
            ProviderException e = assertThrows(ProviderException.class,
                    () -> withKey(provider(fake.url(), Map.of()), Duration.ofMillis(300)).complete(request()));
            assertEquals(ProviderException.Kind.TIMEOUT, e.kind());
        }
    }

    @Test
    void theModelDigestIsThePinnedIdentity() throws Exception {
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(("{\"model\":\"" + MODEL + "\",\"provider\":\"anthropic\"}").getBytes(StandardCharsets.UTF_8)));
        assertEquals(expected, AnthropicProvider.identity(MODEL), "the identity is the SHA-256 of runtime{provider, model} in canonical JSON");
        try (FakeMessagesServer fake = FakeMessagesServer.scripted(FakeMessagesServer.message(MODEL, "{}", "end_turn", 1, 1))) {
            AnthropicProvider p = withKey(provider(fake.url(), Map.of()), Duration.ofSeconds(2));
            assertEquals(expected, p.info().modelDigest(), "the replay key and the card's model_sha256");
            assertEquals("anthropic", p.info().kind());
            assertFalse(p.info().seeds(), "no seed: replayable from the record, never bit-identical");
            assertTrue(p.hosted(), "a cloud API: EXTRACT only");
            // the digest written in the settings must be that identity, or the provider does not start
            assertNotNull(withKey(provider(fake.url(), Map.of("suci.llm.provider.claude.model-digest", expected)), Duration.ofSeconds(2)));
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> withKey(provider(fake.url(), Map.of("suci.llm.provider.claude.model-digest", "a".repeat(64))), Duration.ofSeconds(2)));
            assertTrue(e.getMessage().contains("model-digest"), e.getMessage());
        }
    }

    @Test
    void startRefusesAnAliasALocalResidencyAndAMissingKey() throws Exception {
        for (String alias : List.of("claude-opus-4-5", "claude-3-5-sonnet-latest", "claude-sonnet-latest", "claude-3-7-sonnet", "claude-opus-4")) {
            assertNotNull(AnthropicProvider.aliasRefusal(alias), alias + " moves");
        }
        for (String pinned : List.of("claude-opus-4-5-20251101", "claude-sonnet-4-6", "claude-opus-5-6", "claude-haiku-4-5-20251001", "bank-claude-deployment")) {
            assertNull(AnthropicProvider.aliasRefusal(pinned), pinned + " is pinned");
        }
        try (FakeMessagesServer fake = FakeMessagesServer.scripted(FakeMessagesServer.message(MODEL, "{}", "end_turn", 1, 1))) {
            IllegalArgumentException alias = assertThrows(IllegalArgumentException.class,
                    () -> withKey(provider(fake.url(), Map.of("suci.llm.provider.claude.model", "claude-opus-4-5")), Duration.ofSeconds(2)));
            assertTrue(alias.getMessage().startsWith("suci.llm.provider.claude.model claude-opus-4-5 is an alias"), alias.getMessage());
            assertTrue(fake.requests.isEmpty(), "refused at start: nothing sent");
        }
        IllegalArgumentException local = assertThrows(IllegalArgumentException.class,
                () -> provider("https://api.anthropic.example", Map.of("suci.llm.provider.claude.residency", "local")));
        assertTrue(local.getMessage().contains("never local"), local.getMessage());
        IllegalArgumentException noModel = assertThrows(IllegalArgumentException.class,
                () -> provider("https://api.anthropic.example", Map.of("suci.llm.provider.claude.model", "")));
        assertTrue(noModel.getMessage().contains("model is required"), "no default model: " + noModel.getMessage());
        // off this host a key is required; the refusal comes before any connection is opened
        LlmSettings.Provider far = provider("https://api.anthropic.example", Map.of());
        IllegalArgumentException noKey = assertThrows(IllegalArgumentException.class,
                () -> new AnthropicProvider(far, HostedRoute.settings(far, k -> null), Duration.ofSeconds(1), Duration.ofSeconds(1)));
        assertTrue(noKey.getMessage().contains("api-key is required"), noKey.getMessage());
        IllegalArgumentException plain = assertThrows(IllegalArgumentException.class, () -> HostedRoute.settings(provider("http://api.anthropic.example", Map.of()),
                k -> null));
        assertTrue(plain.getMessage().contains("plain http"), "plain http only to a loopback address: " + plain.getMessage());
    }

    @Test
    void theKeyFileIsReadOnceAtStartAndAnEmptyOneIsRefused() throws Exception {
        Path dir = Files.createTempDirectory("suci-llm-anthropic");
        Path key = Files.writeString(dir.resolve("key"), KEY + "\n");
        Path empty = Files.writeString(dir.resolve("empty"), "\n");
        try (FakeMessagesServer fake = FakeMessagesServer.scripted(FakeMessagesServer.message(MODEL, "{\"items\":[]}", "end_turn", 1, 1))) {
            LlmSettings.Provider p = provider(fake.url(), Map.of("suci.llm.provider.claude.api-key-file", key.toString()));
            new AnthropicProvider(p, Duration.ofSeconds(2), Duration.ofSeconds(2)).complete(request());
            assertEquals(KEY, fake.requests.peek().headers().get("x-api-key"));
            assertFalse(p.toString().contains(KEY), "the settings name the file, never the key");
            LlmSettings.Provider blank = provider(fake.url(), Map.of("suci.llm.provider.claude.api-key-file", empty.toString()));
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> HostedRoute.settings(blank, null));
            assertTrue(e.getMessage().contains("api-key-file"), e.getMessage());
        } finally {
            Files.deleteIfExists(key);
            Files.deleteIfExists(empty);
            Files.deleteIfExists(dir);
        }
    }
}
