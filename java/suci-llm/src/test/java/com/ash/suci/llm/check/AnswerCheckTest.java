// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.check;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.llm.Prompt;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Fable's grounding rule (S14 §1 step 8): a sentence is kept only when every cite names a passage of the prompt and quotes 20 to 300
 * characters of it verbatim. Anything else is dropped and counted, never repaired.
 */
class AnswerCheckTest {

    static final String P1 = "Large exposures must not exceed EUR 250m for any single counterparty group.";
    static final String P2 = "The board reviews the limit framework once a year, in the first quarter.";
    static final List<String> PASSAGES = List.of(P1, P2);

    static JsonNode answer(String json) {
        OutputCheck.Document d = OutputCheck.document(json, Prompt.ANSWER_SCHEMA);
        assertTrue(d.root() != null, "the test's answer meets the schema: " + d.reason());
        return d.root();
    }

    static String sentence(String text, String cites) {
        return "{\"text\":\"" + text + "\",\"cites\":[" + cites + "]}";
    }

    static String cite(int p, String quote) {
        return "{\"p\":" + p + ",\"quote\":\"" + quote + "\"}";
    }

    @Test
    void aSentenceWithNoCiteIsDroppedAndTheCitedOneIsKept() {
        AnswerCheck.Checked c = AnswerCheck.check(answer("{\"sentences\":[" + sentence("Exposures are capped at EUR 250m.", cite(1, "must not exceed EUR 250m"))
                + "," + sentence("This sentence cites nothing.", "") + "],\"unanswerable\":false}"), PASSAGES);
        assertEquals(1, c.sentences().size());
        assertEquals(1, c.dropped());
        assertTrue(c.answered());
        AnswerCheck.Cite kept = c.sentences().getFirst().cites().getFirst();
        assertEquals(P1.indexOf("must not exceed EUR 250m"), kept.start());
        assertEquals(kept.start() + "must not exceed EUR 250m".length(), kept.end());
    }

    @Test
    void aQuoteNotInItsPassageOrAPassageNotInThePromptDropsTheWholeSentence() {
        String good = cite(1, "must not exceed EUR 250m");
        for (String bad : List.of(cite(2, "must not exceed EUR 250m"), cite(1, "must not exceed EUR 300m"), cite(3, "must not exceed EUR 250m"),
                cite(1, "MUST NOT EXCEED EUR 250M"))) {
            AnswerCheck.Checked c = AnswerCheck.check(answer("{\"sentences\":[" + sentence("A claim.", good + "," + bad) + "],\"unanswerable\":false}"),
                    PASSAGES);
            assertEquals(0, c.sentences().size(), bad);
            assertEquals(1, c.dropped(), bad);
            assertFalse(c.answered(), "no sentence kept is no answer");
        }
    }

    @Test
    void aQuoteOutsideTwentyToThreeHundredCharactersIsDropped() {
        // the schema already refuses these; the rule refuses them again so it never rests on the schema alone
        JsonNode root = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().set("sentences",
                new com.fasterxml.jackson.databind.ObjectMapper().createArrayNode().add(new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                        .put("text", "Short.").set("cites", new com.fasterxml.jackson.databind.ObjectMapper().createArrayNode()
                                .add(new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("p", 1).put("quote", "EUR 250m")))));
        AnswerCheck.Checked c = AnswerCheck.check(root, PASSAGES);
        assertEquals(0, c.sentences().size());
        assertEquals(1, c.dropped());
    }

    @Test
    void unanswerableIsNoAnswerEvenWithSentences() {
        AnswerCheck.Checked c = AnswerCheck.check(answer("{\"sentences\":[" + sentence("Yearly.", cite(2, "reviews the limit framework"))
                + "],\"unanswerable\":true}"), PASSAGES);
        assertEquals(1, c.sentences().size());
        assertFalse(c.answered());
    }

    @Test
    void aQuoteWithFewerThanTwelveLettersOrDigitsGroundsNothing() {
        List<String> table = List.of("| Limit | Value |\n|-------|-------|-------------------|\n| Cap   | EUR 250m |");
        AnswerCheck.Checked rule = AnswerCheck.check(answer("{\"sentences\":[" + sentence("A rule.", cite(1, "|-------|-------|------"))
                + "],\"unanswerable\":false}"), table);
        assertEquals(0, rule.sentences().size(), "verbatim, yet only dashes and bars");
        assertEquals(1, rule.dropped());
        AnswerCheck.Checked words = AnswerCheck.check(answer("{\"sentences\":[" + sentence("Capped.", cite(1, "must not exceed EUR 250m"))
                + "],\"unanswerable\":false}"), PASSAGES);
        assertEquals(1, words.sentences().size(), "twenty letters and digits");
        assertEquals(12, AnswerCheck.wordish("ab cd ef gh ij kl . . ."));
    }
}
