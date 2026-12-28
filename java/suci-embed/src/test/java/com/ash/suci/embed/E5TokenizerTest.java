// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The gate of the pure-Java tokenizer (S11 §3): token ids equal to the Rust tokenizer's (tokenizers 0.23.3, as the worker runs it) on the 60
 * parity texts and on 5,000 lines across scripts. No approximate tokenizer ships: one differing id fails.
 */
class E5TokenizerTest {

    static E5Tokenizer tok;

    @BeforeAll
    static void load() throws Exception {
        tok = E5Tokenizer.load(Fixtures.modelsDir().resolve(Fixtures.MODEL).resolve("tokenizer.json"), 512);
    }

    @Test
    void theSixtyParityTextsHaveTheWorkersIds() throws Exception {
        JsonNode p = Fixtures.parity();
        assertEquals(60, p.path("texts").size());
        for (JsonNode t : p.path("texts")) {
            String prefix = t.path("kind").asText().equals("QUERY") ? "query: " : "passage: ";
            E5Tokenizer.Encoding e = tok.encode(prefix + t.path("text").asText());
            assertArrayEquals(Fixtures.longs(t.path("ids")), e.ids(), t.path("id").asText());
            assertEquals(t.path("truncated").asBoolean(), e.truncated(), t.path("id").asText());
        }
    }

    @Test
    void fiveThousandLinesAcrossScriptsHaveTheWorkersIds() throws Exception {
        JsonNode lines = Fixtures.ids().path("lines");
        assertEquals(5000, lines.size());
        List<String> differ = new ArrayList<>();
        for (JsonNode l : lines) {
            E5Tokenizer.Encoding e = tok.encode(l.path("text").asText());
            if (!java.util.Arrays.equals(Fixtures.longs(l.path("ids")), e.ids()) || e.truncated() != l.path("truncated").asBoolean()) {
                differ.add(l.path("text").asText());
            }
        }
        assertTrue(differ.isEmpty(), differ.size() + " lines differ, the first: " + differ.stream().limit(5).toList());
    }

    @Test
    void specialTokensInTheTextAreTheirIdsAndLongTextsAreCut() {
        E5Tokenizer.Encoding e = tok.encode("a</s>b");
        assertEquals(0, e.ids()[0]);
        assertEquals(2, e.ids()[e.ids().length - 1]);
        assertTrue(java.util.Arrays.stream(e.ids()).filter(i -> i == 2).count() == 2);
        E5Tokenizer.Encoding big = tok.encode("word ".repeat(2000));
        assertEquals(512, big.ids().length);
        assertTrue(big.truncated());
    }
}
