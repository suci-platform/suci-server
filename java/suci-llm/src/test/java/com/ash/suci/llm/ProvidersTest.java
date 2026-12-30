// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.provider.OpenAiCompatibleProvider;
import com.ash.suci.llm.provider.Resilient;
import com.ash.suci.llm.provider.StubProvider;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.ProviderException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The OpenAI-compatible adapter against a fake server on this host (a builder port, loopback only: no network), the retry wrapper and
 * its breaker, the settings, and the production profile's refusal of external providers without the owner's signed allowance.
 */
class ProvidersTest {

    static final ObjectMapper JSON = new ObjectMapper();
    HttpServer server;
    final ConcurrentLinkedQueue<String> bodies = new ConcurrentLinkedQueue<>();
    final ConcurrentLinkedQueue<String> auth = new ConcurrentLinkedQueue<>();

    /** Answers in turn from {@code script}: an HTTP status, then a body; the last entry repeats. */
    int serve(List<Object[]> script) throws IOException {
        AtomicInteger n = new AtomicInteger();
        for (int port = 19495; port <= 19499; port++) {
            try {
                server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
                break;
            } catch (BindException e) {
                server = null;
            }
        }
        if (server == null) {
            throw new IOException("no builder port (19495 to 19499) is free");
        }
        server.createContext("/v1/chat/completions", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String a = ex.getRequestHeaders().getFirst("Authorization");
            auth.add(a == null ? "none" : a);
            Object[] step = script.get(Math.min(n.getAndIncrement(), script.size() - 1));
            int status = (Integer) step[0];
            if (step.length > 2) {
                ex.getResponseHeaders().add("Retry-After", (String) step[2]);
            }
            if (status == 0) {
                try {
                    Thread.sleep(1500);                   // longer than the request timeout
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                status = 200;
            }
            byte[] b = ((String) step[1]).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        return server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    static final String OK = "{\"choices\":[{\"message\":{\"content\":\"{\\\"items\\\":[]}\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":7},\"system_fingerprint\":\"fp_1\"}";

    static LlmSettings.Provider provider(int port, String keyFile) {
        Map<String, String> p = new HashMap<>();
        p.put("suci.llm.providers", "vllm");
        p.put("suci.llm.provider.vllm.base-url", "http://127.0.0.1:" + port + "/v1/");
        p.put("suci.llm.provider.vllm.model", "qwen2.5-7b-instruct");
        p.put("suci.llm.provider.vllm.max-tokens", "512");
        if (keyFile != null) {
            p.put("suci.llm.provider.vllm.api-key-file", keyFile);
        }
        return LlmSettings.from(p::get).providers().getFirst();
    }

    static CompletionRequest request() {
        return new CompletionRequest("system text", "user text", "tier3", Prompt.FACTS_SCHEMA, 0.0, 0L, 4096);
    }

    @Test
    void sendsOneToolFreeRequestAtTemperatureZeroWithTheSchema() throws Exception {
        int port = serve(List.<Object[]>of(new Object[] {200, OK}));
        Path keyDir = Files.createTempDirectory("suci-llm-key");
        Path key = Files.writeString(keyDir.resolve("key"), "sk-local\n");
        try {
            OpenAiCompatibleProvider p = new OpenAiCompatibleProvider(provider(port, key.toString()), Duration.ofSeconds(2), Duration.ofSeconds(2));
            Completion c = p.complete(request());
            assertEquals("{\"items\":[]}", c.text());
            assertEquals(120, c.tokensIn());
            assertEquals(7, c.tokensOut());
            assertEquals("fp_1", c.modelDigest());
            JsonNode sent = JSON.readTree(bodies.peek());
            assertEquals(0.0, sent.get("temperature").asDouble());
            assertEquals(0, sent.get("seed").asInt());
            assertEquals(512, sent.get("max_tokens").asInt(), "never more than the provider's own cap");
            assertFalse(sent.has("tools") || sent.has("functions") || sent.has("tool_choice"), "the model gets no tools");
            assertEquals("json_schema", sent.get("response_format").get("type").asText());
            assertEquals("object", sent.get("response_format").get("json_schema").get("schema").get("type").asText());
            assertEquals(2, sent.get("messages").size());
            assertEquals("Bearer sk-local", auth.peek());
        } finally {
            Files.deleteIfExists(key);
            Files.deleteIfExists(keyDir);
        }
    }

    @Test
    void retriesHonourRetryAfterAndRejectionsAreNotRetried() throws Exception {
        int port = serve(List.of(new Object[] {429, "{\"error\":\"echo of the prompt\"}", "2"}, new Object[] {503, "{}"}, new Object[] {200, OK}));
        List<Duration> waits = new ArrayList<>();
        Resilient r = new Resilient(new OpenAiCompatibleProvider(provider(port, null), Duration.ofSeconds(2), Duration.ofSeconds(5)), 2, 3,
                Duration.ofMillis(10), Duration.ofSeconds(5), 5, Duration.ofSeconds(30), waits::add, null);
        Resilient.Answer a = r.call(request());
        assertEquals(3, a.attempts());
        assertTrue(waits.getFirst().compareTo(Duration.ofSeconds(2)) >= 0, "Retry-After: 2 is honoured: " + waits);
        stop();

        int p2 = serve(List.<Object[]>of(new Object[] {400, "{\"error\":\"bad\"}"}));
        Resilient once = new Resilient(new OpenAiCompatibleProvider(provider(p2, null), Duration.ofSeconds(2), Duration.ofSeconds(2)), 2, 3,
                Duration.ofMillis(1), Duration.ofSeconds(5), 5, Duration.ofSeconds(30), d -> { }, null);
        Resilient.Failed f = assertThrows(Resilient.Failed.class, () -> once.call(request()));
        assertEquals(1, f.attempts(), "a rejected request is not tried again");
        assertEquals(ProviderException.Kind.REJECTED, f.last().kind());
        assertFalse(f.getMessage().contains("bad"), "the provider's body is never in the message");
    }

    @Test
    void aSlowProviderTimesOut() throws Exception {
        int port = serve(List.<Object[]>of(new Object[] {0, OK}));
        OpenAiCompatibleProvider p = new OpenAiCompatibleProvider(provider(port, null), Duration.ofSeconds(1), Duration.ofMillis(300));
        ProviderException e = assertThrows(ProviderException.class, () -> p.complete(request()));
        assertEquals(ProviderException.Kind.TIMEOUT, e.kind());
    }

    @Test
    void theBreakerOpensAndLetsOneTrialThrough() throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        StubProvider failing = new StubProvider("down", Residency.LOCAL, req -> {
            calls.incrementAndGet();
            throw new ProviderException(ProviderException.Kind.UNAVAILABLE, "down");
        });
        Resilient r = new Resilient(failing, 4, 1, Duration.ofMillis(1), Duration.ofSeconds(1), 3, Duration.ofSeconds(30), d -> { }, clock::get);
        for (int i = 0; i < 3; i++) {
            assertThrows(Resilient.Failed.class, () -> r.call(request()));
        }
        assertTrue(r.open());
        assertThrows(Resilient.Failed.class, () -> r.call(request()));
        assertEquals(3, calls.get(), "an open breaker makes no call");
        clock.addAndGet(Duration.ofSeconds(31).toNanos());
        assertThrows(Resilient.Failed.class, () -> r.call(request()));
        assertEquals(4, calls.get(), "after the pause, one trial");
        assertTrue(r.open(), "and its failure opens the breaker again");
    }

    @Test
    void productionRefusesTheStubAndUnsignedExternalProviders() throws Exception {
        Map<String, String> p = new HashMap<>();
        p.put("suci.llm.providers", "cloud,test");
        p.put("suci.llm.provider.cloud.base-url", "https://api.example.com/v1");
        p.put("suci.llm.provider.cloud.model", "big-model");
        p.put("suci.llm.provider.cloud.residency", "external");
        p.put("suci.llm.provider.test.kind", "stub");
        p.put("suci.llm.provider.test.model", "stub-model");
        List<String> refusals = LlmSettings.from(p::get).productionRefusals();
        assertEquals(2, refusals.size(), refusals.toString());
        assertTrue(refusals.get(1).contains("signed by the owner"), refusals.toString());

        p.remove("suci.llm.provider.test.kind");
        p.remove("suci.llm.provider.test.model");
        p.put("suci.llm.providers", "cloud");
        p.put("suci.llm.allow-external", "true");
        KeyPair owner = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path dir = Files.createTempDirectory("suci-llm-owner");
        Path pub = Files.writeString(dir.resolve("owner.pem"), "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(owner.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n");
        try {
            p.put("suci.llm.owner-public-key-file", pub.toString());
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(owner.getPrivate());
            s.update(ExternalAllowance.statement(LlmSettings.from(p::get)).getBytes(StandardCharsets.UTF_8));
            p.put("suci.llm.allow-external-signature", Base64.getEncoder().encodeToString(s.sign()));
            assertTrue(LlmSettings.from(p::get).productionRefusals().isEmpty(), "the owner's signature allows exactly this provider");
            assertNull(ExternalAllowance.refusal(LlmSettings.from(p::get)));
            p.put("suci.llm.provider.cloud.base-url", "https://elsewhere.example.com/v1");
            assertFalse(LlmSettings.from(p::get).productionRefusals().isEmpty(), "a signature never covers a provider the owner did not see");
        } finally {
            Files.deleteIfExists(pub);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void theOpenAiAdapterKeepsTheHostedConnectionRules() {
        // S15 §4: it moved onto HostedHttp, so plain http leaves this host for no one, and the refusal comes at start, before anything is sent
        Map<String, String> p = Map.of("suci.llm.providers", "lan", "suci.llm.provider.lan.base-url", "http://10.20.30.40:8000/v1",
                "suci.llm.provider.lan.model", "m");
        LlmSettings.Provider lan = LlmSettings.from(p::get).providers().getFirst();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new OpenAiCompatibleProvider(lan, Duration.ofSeconds(1), Duration.ofSeconds(1)));
        assertTrue(e.getMessage().contains("plain http"), e.getMessage());
    }

    @Test
    void settingsAreCheckedAndOffWithoutProviders() {
        assertFalse(LlmSettings.off().enabled());
        Map<String, String> p = Map.of("suci.llm.providers", "x", "suci.llm.provider.x.kind", "openai", "suci.llm.provider.x.model", "m");
        assertThrows(IllegalArgumentException.class, () -> LlmSettings.from(p::get), "an openai provider needs its URL");
        assertEquals(List.of("a", "b"), LlmSettings.from(Map.of("suci.llm.providers", "a,b", "suci.llm.provider.a.kind", "stub", "suci.llm.provider.a.model", "m",
                "suci.llm.provider.b.kind", "stub", "suci.llm.provider.b.model", "m", "suci.llm.provider.b.residency", "bank-cloud")::get)
                .within(Residency.BANK_CLOUD).stream().map(LlmSettings.Provider::name).toList());
    }
}
