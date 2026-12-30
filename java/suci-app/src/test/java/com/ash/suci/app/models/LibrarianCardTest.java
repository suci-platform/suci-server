// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The Librarian's shipped model card (S14 §7): it parses, answers only, and its models.lock entry pins the files {@code pieces.json} pins. */
class LibrarianCardTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    static final String MODEL = "phi-4-mini-instruct-q4km";

    @Test
    void theShippedCardAnswersOnlyAndItsLockEntryMatchesThePins() throws Exception {
        JsonNode card;
        try (InputStream in = LibrarianCardTest.class.getResourceAsStream("/model-cards/" + MODEL + ".json")) {
            card = JSON.readTree(in);
        }
        CardDocument d = CardDocument.parse(card);
        assertEquals("LLM", d.kind());
        assertEquals(List.of("en"), d.languages(), "French and German are added once a recorded trial shows them");
        assertTrue(d.usedFor("ANSWER"));
        assertFalse(d.usedFor("EXTRACT"), "the librarian exam says nothing about Tier 3");

        JsonNode pins = JSON.readTree(Files.readAllBytes(Path.of("../../models", MODEL, "pieces.json"))).path("files");
        JsonNode entry = card.path("lockEntry");
        for (String file : List.of("model.gguf", "PROVENANCE.txt")) {
            assertEquals(pins.path(file).path("sha256").asText(), entry.path("files").path(file).path("sha256").asText(), file);
            assertEquals(pins.path(file).path("size").asLong(), entry.path("files").path(file).path("size").asLong(), file);
        }
        assertEquals(pins.path("model.gguf").path("sha256").asText(), d.modelSha256());
        assertEquals(pins.path("card.md").path("sha256").asText(), entry.path("card").path("sha256").asText());
    }
}
