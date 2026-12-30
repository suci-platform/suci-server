// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.search.EmbedSettings;
import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.provider.AnthropicProvider;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Leakage v9, the {@code embedding} family at start (S15 §5, §7): plain {@code http} to a host that is not this one stops the hosted embedder
 * and the hosted language model before anything is opened, with one sentence that names no key. No database and no network: the address is
 * TEST-NET-1 (192.0.2.0/24, never routed), written as an address so nothing is even looked up. Plain http to the loopback address is still
 * taken, so the refusal is about leaving the host and not about http.
 */
@ExtendWith(LeakageV9Recorder.class)
@V9(family = "embedding")
class LeakageV9StartTest {

    static final String OFF_HOST = "http://192.0.2.10:8080";
    static final String KEY = "sk-start-leakv9-0c4e";

    /** One sentence: no line break, a full stop at the end, and no second sentence after one. */
    static void oneSentence(String s, List<String> findings, String what) {
        if (s == null || s.contains("\n") || !s.endsWith(".") || s.matches("(?s).*\\.\\s+[A-Z].*")) {
            findings.add(what + " is not one sentence: " + s);
        }
        if (s != null && s.contains(KEY)) {
            findings.add(what + " names the key");
        }
    }

    static Map<String, String> embedder(String baseUrl) {
        Map<String, String> p = new HashMap<>();
        p.put("suci.search.embed.mode", "off");
        p.put("suci.search.embed.hosted.base-url", baseUrl);
        p.put("suci.search.embed.hosted.residency", "bank-cloud");
        p.put("suci.search.embed.hosted.api-key", KEY);
        return p;
    }

    static Map<String, String> anthropic(String baseUrl) {
        Map<String, String> p = new HashMap<>();
        p.put("suci.llm.providers", "claude");
        p.put("suci.llm.provider.claude.kind", "anthropic");
        p.put("suci.llm.provider.claude.residency", "bank-cloud");
        p.put("suci.llm.provider.claude.base-url", baseUrl);
        p.put("suci.llm.provider.claude.model", "claude-sonnet-4-6");
        return p;
    }

    @Test
    void plainHttpOffThisHostStopsTheHostedEmbedderAtStart() {
        List<String> findings = new ArrayList<>();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> EmbedSettings.from(embedder(OFF_HOST)::get));
        oneSentence(e.getMessage(), findings, "the embedder's refusal");
        if (!e.getMessage().contains("plain http")) {
            findings.add("the embedder's refusal does not say why: " + e.getMessage());
        }
        assertTrue(EmbedSettings.from(embedder("http://127.0.0.1:8080")::get).hostedOn(), "plain http to this host is taken");
        assertEquals(List.of(), findings);
    }

    @Test
    void plainHttpOffThisHostStopsTheHostedLanguageModelAtStart() {
        List<String> findings = new ArrayList<>();
        LlmSettings s = LlmSettings.from(anthropic(OFF_HOST)::get);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new AnthropicProvider(s.providers().getFirst(), Duration.ofSeconds(1), Duration.ofSeconds(1)));
        oneSentence(e.getMessage(), findings, "the language model's refusal");
        assertEquals(List.of(), findings);
    }
}
