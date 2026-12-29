// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A model card's languages (S13 §0): the languages its model passed the exam in. An LLM card must list them; they are part of the hashed card,
 * so changing them is a new card version; a card of another kind may leave them out, and its hash is then what it was before S13.
 */
class CardDocumentLanguagesTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static ObjectNode card(String kind, String role, String file) throws Exception {
        return (ObjectNode) JSON.readTree(CardFixture.card("m", kind, role, file, "a".repeat(64)));
    }

    @Test
    void anLlmCardListsItsLanguagesAndTheyArePartOfItsHash() throws Exception {
        ObjectNode n = card("LLM", "llm", "m.gguf");
        CardDocument en = CardDocument.parse(n);
        assertEquals(List.of("en"), en.languages());
        assertTrue(en.canonical(1).contains("\"languages\":[\"en\"]"));
        n.putArray("languages").add("en").add("fr");
        assertNotEquals(en.canonical(1), CardDocument.parse(n).canonical(1), "another list is another card");
        n.remove("languages");
        assertEquals("An LLM card lists the languages its model passed its exam in, as languages.",
                assertThrows(IllegalArgumentException.class, () -> CardDocument.parse(n)).getMessage());
    }

    @Test
    void languagesAreLowerCaseTwoLetterCodesEachOnce() throws Exception {
        ObjectNode n = card("LLM", "llm", "m.gguf");
        for (String bad : List.of("[\"EN\"]", "[\"eng\"]", "[\"en\",\"en\"]", "[1]", "[]", "\"en\"")) {
            n.set("languages", JSON.readTree(bad));
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> CardDocument.parse(n), bad);
            assertTrue(Character.isUpperCase(e.getMessage().charAt(0)) && e.getMessage().endsWith("."), "one sentence: " + e.getMessage());
        }
    }

    @Test
    void anotherKindMayLeaveThemOutAndItsHashIsUnchanged() throws Exception {
        ObjectNode n = card("EMBED", "embed", "model.onnx");
        CardDocument d = CardDocument.parse(n);
        assertNull(d.languages(), "not limited");
        JsonNode canonical = JSON.readTree(d.canonical(1));
        assertFalse(canonical.has("languages"), "absent, so a card written before S13 hashes as it did");
        n.putArray("languages").add("en");
        assertEquals(List.of("en"), CardDocument.parse(n).languages(), "or list them");
    }
}
