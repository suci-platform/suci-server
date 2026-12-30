// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A model card's usages (S14 §0): an LLM card may say its model answers for the Librarian (ANSWER) besides extracting (EXTRACT). They are
 * part of the hashed card, so a card that adds ANSWER is a new version with its own exam; a card that lists none is EXTRACT only and hashes
 * as it did before S14; only an LLM card may list them.
 */
class CardDocumentUsagesTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static ObjectNode card(String kind, String role, String file) throws Exception {
        return (ObjectNode) JSON.readTree(CardFixture.card("m", kind, role, file, "a".repeat(64)));
    }

    @Test
    void aCardWithNoUsagesExtractsOnlyAndHashesAsBefore() throws Exception {
        CardDocument d = CardDocument.parse(card("LLM", "llm", "m.gguf"));
        assertNull(d.usages());
        assertTrue(d.usedFor("EXTRACT"));
        assertFalse(d.usedFor("ANSWER"), "the Librarian needs a card that says ANSWER");
        assertFalse(JSON.readTree(d.canonical(1)).has("usages"), "absent, so a card written before S14 hashes as it did");
    }

    /** The bytes of an LLM card with no usages, as the s13-batch code writes them (Fable L2): S14 does not change its hash. */
    @Test
    void aCardWithNoUsagesKeepsItsPreS14Bytes() throws Exception {
        String canonical = CardDocument.parse(card("LLM", "llm", "m.gguf")).canonical(1);
        assertEquals("{\"humanOversight\":\"A validator.\",\"intendedUse\":\"Testing.\",\"kind\":\"LLM\",\"languages\":[\"en\"],\"limits\":\"None known.\","
                + "\"lockEntry\":{\"card\":{\"path\":\"m/card.md\",\"sha256\":\"" + "d".repeat(64) + "\"},\"files\":{\"m.gguf\":{\"sha256\":\""
                + "a".repeat(64) + "\",\"size\":10}},\"licence\":\"MIT\",\"licence_evidence\":{\"line\":\"license: mit\",\"url\":"
                + "\"https://example.invalid/licence\"},\"revision\":\"r1\",\"role\":\"llm\",\"source\":\"https://example.invalid/m\"},\"model\":\"m\","
                + "\"monitoring\":\"Exams.\",\"outOfScopeUse\":\"Everything else.\",\"owner\":\"Model risk\",\"riskTier\":\"LOW\","
                + "\"trainingData\":\"Synthetic.\",\"version\":1}", canonical);
        assertEquals("cecdb6603566563e8c2579e8e20e53082c7d554e1beff0ead7f458ff71e9b05e", com.ash.suci.llm.Hashes.sha256(canonical));
    }

    @Test
    void anLlmCardMayAnswerAndItsUsagesArePartOfItsHash() throws Exception {
        ObjectNode n = card("LLM", "llm", "m.gguf");
        String before = CardDocument.parse(n).canonical(1);
        n.putArray("usages").add("EXTRACT").add("ANSWER");
        CardDocument d = CardDocument.parse(n);
        assertEquals(List.of("EXTRACT", "ANSWER"), d.usages());
        assertTrue(d.usedFor("ANSWER") && d.usedFor("EXTRACT"));
        assertTrue(d.canonical(1).contains("\"usages\":[\"EXTRACT\",\"ANSWER\"]"));
        assertNotEquals(before, d.canonical(1), "another use is another card");
        n.putArray("usages").add("ANSWER");
        assertFalse(CardDocument.parse(n).usedFor("EXTRACT"), "a card may answer only");
    }

    @Test
    void usagesAreKnownEachOnceAndOnlyAnLlmCardListsThem() throws Exception {
        ObjectNode n = card("LLM", "llm", "m.gguf");
        for (String bad : List.of("[\"answer\"]", "[\"ANSWER\",\"ANSWER\"]", "[]", "[\"CHAT\"]", "[1]", "\"ANSWER\"", "[\"EXTRACT\",\"ANSWER\",\"EXTRACT\"]")) {
            n.set("usages", JSON.readTree(bad));
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> CardDocument.parse(n), bad);
            assertTrue(Character.isUpperCase(e.getMessage().charAt(0)) && e.getMessage().endsWith("."), "one sentence: " + e.getMessage());
        }
        ObjectNode embed = card("EMBED", "embed", "model.onnx");
        embed.putArray("usages").add("ANSWER");
        assertEquals("Only an LLM card lists usages.", assertThrows(IllegalArgumentException.class, () -> CardDocument.parse(embed)).getMessage());
    }
}
