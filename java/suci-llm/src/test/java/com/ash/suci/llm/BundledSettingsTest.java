// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.llm.LlmGateway.Residency;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The provider kind {@code bundled} (S13 §0): no base URL, always local, the bundled model and one request at a time unless set otherwise. */
class BundledSettingsTest {

    static LlmSettings settings(Map<String, String> m) {
        return LlmSettings.from(m::get);
    }

    @Test
    void theBundledKindNeedsNoUrlAndDefaultsToTheBundledModelOneRequestAtATime() {
        LlmSettings s = settings(Map.of("suci.llm.providers", "bundled", "suci.llm.provider.bundled.kind", "bundled"));
        LlmSettings.Provider p = s.providers().getFirst();
        assertEquals("bundled", p.kind());
        assertEquals(Residency.LOCAL, p.residency());
        assertEquals(LlmSettings.BUNDLED_MODEL, p.model());
        assertEquals("phi-4-mini-instruct-q4km", p.model());
        assertEquals(1, p.concurrency());
        assertEquals(null, p.baseUrl());
        assertTrue(s.productionRefusals().isEmpty(), "the production profile accepts it");
    }

    @Test
    void anotherModelFolderMayBeNamed() {
        LlmSettings s = settings(Map.of("suci.llm.providers", "local", "suci.llm.provider.local.kind", "BUNDLED", "suci.llm.provider.local.model", "my-model"));
        assertEquals("my-model", s.providers().getFirst().model());
    }

    @Test
    void theBundledModelIsAlwaysLocal() {
        for (String r : new String[] {"bank-cloud", "external"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> settings(Map.of("suci.llm.providers", "bundled",
                    "suci.llm.provider.bundled.kind", "bundled", "suci.llm.provider.bundled.residency", r)));
            assertEquals("llm.provider.bundled is the bundled model, which is always local", e.getMessage());
        }
    }

    @Test
    void anOpenAiProviderStillNeedsItsUrlAndAnUnknownKindIsRefused() {
        assertEquals("llm.provider.x.base-url is an http or https URL", assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of("suci.llm.providers", "x", "suci.llm.provider.x.model", "m"))).getMessage());
        assertEquals("llm.provider.x.kind is openai, anthropic, bundled or stub", assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of("suci.llm.providers", "x", "suci.llm.provider.x.kind", "cohere", "suci.llm.provider.x.model", "m"))).getMessage());
        assertEquals("llm.provider.x.base-url is an http or https URL", assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of("suci.llm.providers", "x", "suci.llm.provider.x.kind", "anthropic", "suci.llm.provider.x.model", "m"))).getMessage(),
                "the anthropic kind (S15) needs its URL as openai does");
    }
}
