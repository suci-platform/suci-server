// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.check;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.llm.check.OutputCheck.NumberStyle;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

/**
 * A value is grounded in its span when the span writes the same number, read the way the passage's language writes numbers: English
 * groups with ',' and marks decimals with '.', French and German the other way round, and all group with spaces (no-break, thin, narrow
 * no-break). Where the language is unknown a number counts only when it has one reading.
 */
class NumberGroundingTest {

    static final JsonNodeFactory F = JsonNodeFactory.instance;
    static final ObjectMapper JSON = new ObjectMapper();

    static boolean in(String value, String span, String lang) {
        return OutputCheck.inSpan(F.textNode(value), span, NumberStyle.of(lang));
    }

    static boolean in(BigDecimal value, String span, String lang) {
        return OutputCheck.inSpan(F.numberNode(value), span, NumberStyle.of(lang));
    }

    @Test
    void languagesPickTheirStyle() {
        assertEquals(NumberStyle.ENGLISH, NumberStyle.of("en"));
        assertEquals(NumberStyle.ENGLISH, NumberStyle.of("en-CA"));
        assertEquals(NumberStyle.CONTINENTAL, NumberStyle.of("fr"));
        assertEquals(NumberStyle.CONTINENTAL, NumberStyle.of("fr-CA"));
        assertEquals(NumberStyle.CONTINENTAL, NumberStyle.of("DE"));
        assertEquals(NumberStyle.CONTINENTAL, NumberStyle.of("de_CH"));
        assertEquals(NumberStyle.UNKNOWN, NumberStyle.of(null));
        assertEquals(NumberStyle.UNKNOWN, NumberStyle.of("und"));
        assertEquals(NumberStyle.UNKNOWN, NumberStyle.of("xx"));
    }

    @Test
    void english() {
        assertTrue(in("7.25", "a ratio of 7.25 %", "en"));
        assertTrue(in("250000000", "EUR 250,000,000", "en"));
        assertTrue(in("1500.5", "USD 1,500.50", "en"));
        assertTrue(in(new BigDecimal("1500.5"), "USD 1,500.50", "en"));
        assertTrue(in("1500", "1,500 accounts", "en"));
        assertTrue(in("50000000", "50 000 000", "en"));
        assertTrue(in("50000000", "50\u202f000\u202f000", "en"));
        assertFalse(in("1.5", "1,500 accounts", "en"), "',' groups thousands in English");
        assertFalse(in("7250", "7.25 %", "en"));
    }

    @Test
    void frenchAndGerman() {
        for (String l : new String[] {"fr", "de"}) {
            assertTrue(in("7.25", "un ratio de 7,25 %", l), l);
            assertTrue(in(new BigDecimal("7.25"), "7,25 %", l), l + ": a JSON number always has a '.' decimal mark");
            assertTrue(in("7,25", "7,25 %", l), l);
            assertTrue(in("1500000", "EUR 1.500.000", l), l);
            assertTrue(in("1500000", "1\u202f500\u202f000 EUR", l), l + ": narrow no-break space");
            assertTrue(in("1500000", "1\u2009500\u2009000 EUR", l), l + ": thin space");
            assertTrue(in("1500000", "1\u00a0500\u00a0000 EUR", l), l + ": no-break space");
            assertTrue(in("1234567.89", "1.234.567,89 EUR", l), l);
            assertTrue(in("1234567.89", "1 234 567,89 EUR", l), l);
            assertTrue(in("1.5", "1,5 Mrd.", l), l);
            assertTrue(in("28.25", "28,25 %", l), l);
            assertFalse(in("1500", "1,500 %", l), l + ": ',' is the decimal mark");
            assertFalse(in("7.3", "7,25 %", l), l);
        }
    }

    @Test
    void ambiguousNumbers() {
        // 1,500 and 1.500: a thousand and a half in one style, one and a half in the other
        assertTrue(in("1500", "1,500", "en"));
        assertTrue(in("1.5", "1,500", "fr"));
        assertTrue(in("1500", "1.500", "de"));
        assertTrue(in("1.5", "1.500", "en"));
        assertFalse(in("1500", "1.500", "en"));
        assertFalse(in("1500", "1,500", "fr"));
        // no language: only where both readings agree
        assertFalse(in("1500", "1,500", "und"));
        assertFalse(in("1.5", "1,500", null));
        assertTrue(in("1500000", "1 500 000", "und"));
        assertTrue(in("250000000", "EUR 250,000,000", null), "two ',' cannot be decimal marks: one reading");
        assertTrue(in("1234567.89", "1.234.567,89", null));
        assertTrue(in("12", "12 %", null));
        assertTrue(in("7.25", "7,25 %", null), "',' before two digits cannot group thousands: every reading agrees");
        assertFalse(in("7250", "7.250", null));
        // the decimal mark of the other style, where it cannot group thousands, is read as a decimal mark
        assertTrue(in("7.25", "7,25 %", "en"));
        assertTrue(in("7.25", "7.25 %", "fr"));
        // malformed groups are not numbers
        assertFalse(in("1500", "1,50,0", "en"));
        assertFalse(in("12345", "12.34.5", "de"));
        assertFalse(in("125", "1,2,5", "en"));
    }

    @Test
    void negativeListedAndPartialNumbers() {
        assertTrue(in("-0.75", "a change of -0,75 point", "fr"));
        assertTrue(in("1500", "1,500, 20 of them", "en"), "a list after a number");
        assertTrue(in("1.5", "entre 1,5, 2 et 3", "fr"));
        assertTrue(in("25", "7,25 %", null), "a value written verbatim in the span is grounded, as before");
        assertFalse(in("7.26", "7,25, 8 et 9", "fr"));
    }

    @Test
    void theCheckReadsThePassageLanguage() throws Exception {
        String passage = "Le coussin passe à 1,500 % au 31 décembre.";
        String schema = "{\"type\":\"object\",\"properties\":{\"items\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{"
                + "\"value\":{\"type\":\"string\"},\"span\":{\"type\":\"string\"}},\"required\":[\"value\",\"span\"]}}},\"required\":[\"items\"]}";
        String answer = "{\"items\":[{\"value\":\"1.5\",\"span\":\"1,500 %\"}]}";
        OutputCheck.Checked fr = OutputCheck.check(answer, schema, passage, Redaction.none(passage), "fr");
        assertEquals(1, fr.items().size());
        assertEquals(0, fr.dropped());
        OutputCheck.Checked unknown = OutputCheck.check(answer, schema, passage, Redaction.none(passage));
        assertEquals(0, unknown.items().size());
        assertEquals(1, unknown.dropped());
        JsonNode kept = fr.items().get(0);
        assertEquals(passage.indexOf("1,500 %"), kept.path("start").asInt());
    }

    @Test
    void scaleWords() {
        assertTrue(in("15000000", "at least GBP 15 million.", "en"));
        assertTrue(in(new BigDecimal("15000000"), "at least GBP 15 million.", "en"));
        assertTrue(in("2500000000", "EUR 2.5 billion", "en"));
        assertTrue(in("25000000", "USD 25 millions", "fr"));
        assertTrue(in("2500000000", "2,5 milliards d'euros", "fr"));
        assertTrue(in("5000000", "unter GBP 5 Mio.", "de"));
        assertTrue(in("1500000000", "1,5 Mrd. EUR", "de"));
        assertTrue(in("2000000000000", "2 Billionen", "de"), "a German Billion is a million million");
        assertFalse(in("2000000000", "2 Billionen", "de"));
        assertFalse(in("2000000000", "2 billion", null), "billion is ambiguous without a language");
        assertTrue(in("2000000", "2 million", null));
        assertFalse(in("600000000", "60 Mio. EUR", "de"), "the wrong value is still wrong");
        assertFalse(in("15000000", "15 millionaires", "en"), "a scale word, not the start of another word");
        assertFalse(in("15000000", "15 % of a million", "en"));
    }

    @Test
    void currencyAndPercentAroundTheValue() {
        assertTrue(in("109,25%", "doit rester au-dessus de 109,25 %.", "fr"), "percent with or without a space");
        assertTrue(in("109.25%", "au-dessus de 109,25\u00a0%", "fr"));
        assertTrue(in("47%", "set at 47 %", "en"));
        assertFalse(in("47%", "set at 47 days", "en"), "a percent sign must follow the number");
        assertTrue(in("CAD 60000000", "au-dessus de CAD 60 000 000.", "fr"));
        assertTrue(in("250000000 USD", "USD 250,000,000", "en"));
        assertFalse(in("EUR 60000000", "au-dessus de CAD 60 000 000.", "fr"), "the currency must be the span's");
        assertFalse(in("14 days", "s'établit à 14 jours.", "fr"), "a unit the span does not write");
        assertFalse(in("must be at least 20,000,000 USD", "the daily VaR", "en"));
    }

    @Test
    void aSpanWithACapitalisedFirstLetterIsThePassagesText() {
        String passage = "At Glenbridge Bank, the leverage ratio is set at 105.25%. The figure is checked.";
        String schema = "{\"type\":\"object\",\"properties\":{\"items\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{"
                + "\"value\":{\"type\":\"string\"},\"span\":{\"type\":\"string\"}},\"required\":[\"value\",\"span\"]}}},\"required\":[\"items\"]}";
        OutputCheck.Checked c = OutputCheck.check("{\"items\":[{\"value\":\"105.25\",\"span\":\"The leverage ratio is set at 105.25%\"},"
                + "{\"value\":\"105.25\",\"span\":\"THE leverage ratio is set at 105.25%\"},{\"value\":\"105.25\",\"span\":\"The Leverage ratio is set at 105.25%\"}]}",
                schema, passage, Redaction.none(passage), "en");
        assertEquals(1, c.items().size());
        assertEquals(2, c.dropped(), "only the first letter's case may differ");
        assertEquals("the leverage ratio is set at 105.25%", c.items().get(0).path("span").asText());
        assertEquals(passage.indexOf("the leverage"), c.items().get(0).path("start").asInt());
    }
}
