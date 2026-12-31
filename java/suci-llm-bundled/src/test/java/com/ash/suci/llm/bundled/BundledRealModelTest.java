// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.Prompt;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The real bundled model, through the real runtime package of {@code suci-models} (opt-in: {@code SUCI_TEST_LLM_MODEL=1}; the models folder from
 * {@code SUCI_MODELS_DIR}, else the {@code suci-models} checkout beside this one; skipped when absent unless {@code SUCI_TEST_REQUIRE_MODELS=1}).
 * It joins the 51 pieces (2.5 GB, under target/), starts llama-server, extracts from one English passage, and checks that the same request gives the
 * same bytes across a restart, that the log holds no passage text, and that the pins match. About 1–3 minutes and 4 GB of memory.
 */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_LLM_MODEL", matches = "1")
class BundledRealModelTest {

    static final String PASSAGE = "Northwind Quarry Bank capped the revolving facility at EUR 5,000,000 on 31 March 2026, and the margin is 2.5%.";

    static Path modelsDir() {
        String set = System.getenv("SUCI_MODELS_DIR");
        Path dir = set != null && !set.isBlank() ? Path.of(set) : Path.of("").toAbsolutePath().resolve("../../../suci-models").normalize();
        boolean there = Files.isDirectory(dir.resolve(LlmSettings.BUNDLED_MODEL));
        if (!there && "1".equals(System.getenv("SUCI_TEST_REQUIRE_MODELS"))) {
            throw new AssertionError("SUCI_TEST_REQUIRE_MODELS=1 and there is no " + LlmSettings.BUNDLED_MODEL + " in " + dir);
        }
        Assumptions.assumeTrue(there, "no suci-models checkout at " + dir);
        return dir;
    }

    @Test
    void thePinnedModelRunsOnThePinnedRuntimeAndAnswersTheSameBytesAcrossARestart() throws Exception {
        Path models = modelsDir();
        Path home = Files.createDirectories(Path.of("target", "real-model-home").toAbsolutePath());
        Map<String, String> props = new HashMap<>();
        props.put("suci.llm.providers", "bundled");
        props.put("suci.llm.request-timeout-seconds", "300");
        props.put("suci.llm.reservation-seconds", "600");
        LlmSettings llm = LlmSettings.from(props::get);
        BundledSettings s = BundledSettings.from(k -> null, models, home, "real-test");
        BundledTestKit.Records records = new BundledTestKit.Records();
        BundledProvider p = BundledProvider.create(llm.providers().getFirst(), llm, s, records);
        try {
            assertEquals("791720016e014bea62ad5ede224d8fc7dab0ea473051c222ea14af108a55924e", p.info().modelDigest(), "the pin in the jar");
            // the gateway's own prompt and schema, as Tier 3 sends them
            String schema = com.ash.suci.llm.Hashes.canonical(Prompt.FACTS_SCHEMA);
            Prompt prompt = new Prompt(Prompt.FACTS, 1, Prompt.FACTS_TEMPLATE, com.ash.suci.llm.Hashes.sha256(Prompt.FACTS_TEMPLATE), schema);
            Prompt.Rendered r = prompt.render(PASSAGE, schema);
            CompletionRequest req = new CompletionRequest(r.system(), r.user(), "facts", schema, 0, 1234L, 1024);
            List<String> answers = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                Completion c = p.complete(req);
                assertEquals(p.info().modelDigest(), c.modelDigest());
                answers.add(c.text());
            }
            p.restart();
            for (int i = 0; i < 3; i++) {
                answers.add(p.complete(req).text());
            }
            new ObjectMapper().readTree(answers.getFirst());
            assertTrue(answers.stream().allMatch(answers.getFirst()::equals), "the same bytes every time, across a restart: " + answers);
            assertTrue(answers.getFirst().contains("5,000,000") || answers.getFirst().contains("5000000"), answers.getFirst());
            String log = Files.readString(home.resolve("logs/llm-bundled.log"), StandardCharsets.UTF_8);
            assertFalse(log.contains("Northwind") || log.contains("revolving facility"), "the log never holds passage text");
            // S13 review item 20: the log is the server user's alone (rw-------; an owner-only ACL where there are no POSIX modes)
            assertTrue(PinnedFolder.ownerOnly(home.resolve("logs/llm-bundled.log")), "the child's log is owner-only");
            assertTrue(PinnedFolder.ownerOnly(home.resolve("run")) && PinnedFolder.ownerOnly(home.resolve("cache/runtime")), "run/ and cache/runtime");
            assertEquals(2, records.count("ALLOWED", "start"));
        } finally {
            p.close();
        }
    }
}
