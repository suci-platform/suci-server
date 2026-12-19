// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.extract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Tier 1 quantities against a golden set: three banking documents in which every quantity a reader would take as a fact is marked
 * {@code {{text|KIND OP VALUE UNIT}}}. The marks are taken out, the extractor reads the plain text, and each fact it gives must match a mark
 * exactly (span, kind, operator, value, unit or currency). Precision is held at 0.98 or better; recall is recorded. Numbers that are not
 * facts (article numbers, years, headcounts, impossible dates) are in the text unmarked, so any fact found there costs precision.
 */
class QuantitiesTest {

    static final Pattern MARK = Pattern.compile("\\{\\{(.+?)\\|([A-Z]+) (\\S+) (\\S+)(?: (\\S+))?\\}\\}");
    final Tier1 tier1 = Tier1.standard(null, null);

    record Expected(int start, int end, String kind, String op, String value, String unit) {
    }

    record Golden(String text, List<Expected> expected) {
    }

    static Golden golden(String resource) throws IOException {
        String marked;
        try (InputStream in = QuantitiesTest.class.getResourceAsStream(resource)) {
            marked = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        StringBuilder plain = new StringBuilder();
        List<Expected> out = new ArrayList<>();
        Matcher m = MARK.matcher(marked);
        int last = 0;
        while (m.find()) {
            plain.append(marked, last, m.start());
            int start = plain.length();
            plain.append(m.group(1));
            out.add(new Expected(start, plain.length(), m.group(2), m.group(3), m.group(4), m.group(5) == null ? "-" : m.group(5)));
            last = m.end();
        }
        plain.append(marked.substring(last));
        return new Golden(plain.toString(), out);
    }

    static boolean matches(Expected e, Quantities.Fact f) {
        if (e.start() != f.start() || e.end() != f.end() || !e.kind().equals(f.kind().name()) || !e.op().equals(f.op())) {
            return false;
        }
        String unit = f.currency() != null ? f.currency() : f.unitUcum() != null ? f.unitUcum() : "-";
        if (!e.unit().equals(unit)) {
            return false;
        }
        if (f.kind() == Quantities.Kind.DATE) {
            return LocalDate.parse(e.value()).equals(f.valueDate());
        }
        if (e.value().contains("..")) {
            String[] r = e.value().split("\\.\\.");
            return f.valueHi() != null && new BigDecimal(r[0]).compareTo(f.value()) == 0 && new BigDecimal(r[1]).compareTo(f.valueHi()) == 0;
        }
        return f.valueHi() == null && new BigDecimal(e.value()).compareTo(f.value()) == 0;
    }

    @Test
    void theGoldenSetIsReadWithPrecisionOfAtLeast098AndItsRecallIsRecorded() throws Exception {
        int expected = 0, found = 0, right = 0;
        List<String> wrong = new ArrayList<>(), missed = new ArrayList<>();
        for (String r : List.of("/facts/golden-1.md", "/facts/golden-2.md", "/facts/golden-3.md")) {
            Golden g = golden(r);
            List<Quantities.Fact> facts = Quantities.find(g.text(), tier1.extract(g.text()).extracts());
            expected += g.expected().size();
            found += facts.size();
            List<Expected> open = new ArrayList<>(g.expected());
            for (Quantities.Fact f : facts) {
                Expected hit = open.stream().filter(e -> matches(e, f)).findFirst().orElse(null);
                if (hit != null) {
                    right++;
                    open.remove(hit);
                } else {
                    wrong.add(r + ": " + Quantities.describe(f) + " at " + f.spanRef());
                }
            }
            for (Expected e : open) {
                missed.add(r + ": " + e + " '" + g.text().substring(e.start(), e.end()) + "'");
            }
        }
        double precision = found == 0 ? 0 : (double) right / found, recall = (double) right / expected;
        String report = "Tier 1 quantities, golden set: " + expected + " marked, " + found + " found, " + right + " right; precision "
                + String.format(java.util.Locale.ROOT, "%.4f", precision) + ", recall " + String.format(java.util.Locale.ROOT, "%.4f", recall)
                + "\nwrong:\n  " + String.join("\n  ", wrong) + "\nmissed:\n  " + String.join("\n  ", missed) + "\n";
        System.out.println(report);
        java.nio.file.Files.createDirectories(java.nio.file.Path.of("target"));
        java.nio.file.Files.writeString(java.nio.file.Path.of("target", "quantities-golden.txt"), report);
        assertTrue(expected >= 300, "the golden set holds at least 300 quantities: " + expected);
        assertTrue(precision >= 0.98, report);
        assertTrue(recall >= 0.90, report);
    }

    @Test
    void theSameTextAlwaysGivesTheSameFacts() throws Exception {
        Golden g = golden("/facts/golden-2.md");
        List<Quantities.Fact> a = Quantities.find(g.text(), tier1.extract(g.text()).extracts());
        List<Quantities.Fact> b = Quantities.find(new String(g.text().toCharArray()), Tier1.standard(null, null).extract(g.text()).extracts());
        assertEquals(a, b);
    }

    @Test
    void operatorsRangesConceptsAndAsOfDates() {
        String text = """
                ---
                as_of: 2026-06-30
                ---
                # Limits

                The CET1 ratio must be at least 4.5%. Large exposures must not exceed EUR 250m.

                As at 31 December 2026 the leverage ratio was 5.1%.

                ## Position as of 2027-03-31

                Haircuts are between 15% and 25%.
                """;
        List<Quantities.Fact> f = Quantities.find(text, tier1.extract(text).extracts());
        assertEquals(6, f.size(), f.stream().map(Quantities::describe).toList().toString());
        Quantities.Fact cet1 = f.get(0);
        assertEquals(">=", cet1.op());
        assertEquals("urn:suci:vocab:CET1Capital", cet1.concept());
        assertEquals(LocalDate.parse("2026-06-30"), cet1.asOf(), "the front matter's date");
        Quantities.Fact large = f.get(1);
        assertEquals("<=", large.op());
        assertEquals("EUR", large.currency());
        assertEquals(0, new BigDecimal("250000000").compareTo(large.value()));
        assertEquals("EUR 250m", large.valueText());
        assertEquals("urn:suci:vocab:LargeExposure", large.concept());
        Quantities.Fact date = f.get(2);
        assertEquals(Quantities.Kind.DATE, date.kind());
        assertNull(date.asOf(), "the as-of date itself has none");
        Quantities.Fact lev = f.get(3);
        assertEquals(LocalDate.parse("2026-12-31"), lev.asOf(), "the paragraph's as-of phrase");
        assertEquals("urn:suci:vocab:LeverageRatio", lev.concept());
        Quantities.Fact haircut = f.get(5);
        assertEquals("between", haircut.op());
        assertEquals(0, new BigDecimal("25").compareTo(haircut.valueHi()));
        assertEquals(LocalDate.parse("2027-03-31"), haircut.asOf(), "the heading's as-of phrase");
        assertEquals("urn:suci:vocab:Haircut", haircut.concept());
    }

    @Test
    void tableCellsAreTypedByTheirHeadersAndPointAtTheirCell() {
        String text = "# T\n\n| Name | Limit (EUR m) | Usage % | Count |\n|---|---:|---:|---:|\n| CET1 | 5 | 40.5 | 3 |\n| Desk A | 12.5 | 7 | 4 |\n";
        List<Quantities.Fact> f = Quantities.find(text, tier1.extract(text).extracts());
        assertEquals(6, f.size(), f.stream().map(Quantities::describe).toList().toString());
        Quantities.Fact first = f.getFirst();
        assertEquals(Quantities.Kind.AMOUNT, first.kind());
        assertEquals("EUR", first.currency());
        assertEquals(0, new BigDecimal("5000000").compareTo(first.value()));
        assertEquals("5", first.valueText());
        assertEquals("t=1,r=1,c=2", first.tableRef());
        assertEquals("t1r1", first.subject());
        assertEquals("urn:suci:vocab:CET1Capital", first.concept(), "the row's term");
        assertEquals("5", text.substring(first.start(), first.end()));
        Quantities.Fact usage = f.get(4);
        assertEquals("urn:suci:column:usage", usage.concept(), "the header's predicate");
        assertEquals(Quantities.Kind.COUNT, f.get(5).kind());
        assertEquals("t=1,r=2,c=4", f.get(5).tableRef());
    }
}
