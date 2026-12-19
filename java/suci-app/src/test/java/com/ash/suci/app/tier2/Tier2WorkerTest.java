// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.persistence.PgDock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Against the real worker (suci-ml), only when {@code SUCI_TEST_ML_ENDPOINT} names it ({@code host:port}): its runtime facts, and that the
 * offsets it gives, turned into Java offsets, are the places of the words in a text with characters outside the BMP.
 */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_ML_ENDPOINT", matches = ".+")
class Tier2WorkerTest {

    @Test
    void theRealWorkersAnswersLandOnTheWordsOfTheDocument() {
        String endpoint = System.getenv("SUCI_TEST_ML_ENDPOINT");
        List<String> labels = List.of("person", "organization", "location");
        Tier2Settings s = new Tier2Settings(List.of(), endpoint, labels, 0.5, "", 384, 1, Duration.ofSeconds(60), 2, Duration.ofMillis(200), 4);
        String doc = "😀 Angela Merkel visited Deutsche Bank in Frankfurt.\n\nTim Cook met Sundar Pichai in Cupertino 😀.\n";
        try (Tier2Client c = Tier2Client.connect(s)) {
            var info = c.info();
            assertEquals(64, info.getRuntime().getModelSha256().length());
            assertTrue(info.getMaxTokens() >= 384);
            var r = new Tier2Extractor(c, s).extract(doc, UUID.randomUUID(), "urn:dn:cn=X,o=Bank@1");
            assertFalse(r.rows().isEmpty(), "the worker found something");
            for (PgDock.Extraction e : r.rows()) {
                String[] span = e.spanRef().substring("char=".length()).split(",");
                String at = doc.substring(Integer.parseInt(span[0]), Integer.parseInt(span[1]));
                assertTrue(e.valueJson().contains("\"text\":\"" + at + "\""), e.spanRef() + " " + e.valueJson());
            }
            assertEquals(r.resultSha256(), new Tier2Extractor(c, s).extract(doc, UUID.randomUUID(), "urn:dn:cn=X,o=Bank@1").resultSha256());
        }
    }
}
