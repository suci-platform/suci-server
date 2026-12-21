// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.extract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class Tier1Test {

    static final String POLICY = """
            ---
            title: Counterparty Credit Policy
            owner: Chief Risk Officer
            effective: 2027-03-01
            tags: [credit, limits]
            ---
            # Counterparty Credit Policy

            Counterparty credit risk is managed against the risk appetite. The unsecured limit for a non-bank financial group is
            EUR 50,000,000; for sovereigns it is USD 1.5 billion. Credit risk outside these limits goes to the Credit Risk Committee.

            ## Limits by counterparty

            | Counterparty | LEI | Limit |
            |---|---|---:|
            | Apple Inc. | HWUPKR0MPOU8FGXBT394 | 25,000,000 EUR |
            | Example Bank | 529900T8BM49AURSDO56 | 10 m EUR |

            Eligible collateral includes ISIN US0378331005 (not US0378331006). Settlement to IBAN DE89 3704 0044 0532 0130 00,
            BIC COBADEFFXXX. CONTROLS are tested under KC-1042 and CTRL-77.
            """;

    final Tier1 tier1 = Tier1.standard(null, null);
    final DocumentText texts = new DocumentText(new PdfText(PdfText.Settings.DEFAULT));

    @Test
    void findsWhatTheDocumentSaysAndOnlyWhereChecksHold() {
        var r = tier1.extract(texts.read(POLICY.getBytes(StandardCharsets.UTF_8), "text/markdown; charset=utf-8").text());
        assertTrue(r.warnings().isEmpty(), r.warnings().toString());
        Map<Extract.Kind, List<Extract>> by = r.extracts().stream().collect(Collectors.groupingBy(Extract::kind));

        Map<String, Object> fm = by.get(Extract.Kind.FRONTMATTER).stream().collect(Collectors.toMap(Extract::label, Extract::value));
        assertEquals("Counterparty Credit Policy", fm.get("title"));
        assertEquals(List.of("credit", "limits"), fm.get("tags"));
        assertTrue(String.valueOf(fm.get("effective")).startsWith("2027-03-01"));

        var table = by.get(Extract.Kind.TABLE).getFirst();
        assertEquals("Limits by counterparty", table.label());
        @SuppressWarnings("unchecked")
        var rows = (List<List<String>>) ((Map<String, Object>) table.value()).get("rows");
        assertEquals(List.of("Apple Inc.", "HWUPKR0MPOU8FGXBT394", "25,000,000 EUR"), rows.getFirst());

        var ids = by.get(Extract.Kind.IDENTIFIER).stream().map(e -> e.label() + ":" + e.value()).toList();
        assertTrue(ids.contains("LEI:HWUPKR0MPOU8FGXBT394"), ids.toString());
        assertFalse(ids.contains("LEI:529900T8BM49AURSDO56"), "a wrong check digit is no LEI: " + ids);
        assertTrue(ids.contains("ISIN:US0378331005"));
        assertFalse(ids.contains("ISIN:US0378331006"));
        assertTrue(ids.contains("IBAN:DE89370400440532013000"), ids.toString());
        assertTrue(ids.contains("BIC:COBADEFFXXX"));
        assertFalse(ids.stream().anyMatch(i -> i.contains("CONTROLS")), "a capitalised word is not a BIC");
        assertTrue(ids.containsAll(List.of("CONTROL:KC-1042", "CONTROL:CTRL-77")));

        var terms = by.get(Extract.Kind.TERM).stream().map(Extract::label).toList();
        assertTrue(terms.contains("suci:CounterpartyCreditRisk") && terms.contains("suci:UnsecuredLimit") && terms.contains("suci:CreditRiskCommittee"));
        assertEquals(1, terms.stream().filter("suci:CounterpartyCreditRisk"::equals).count(), "the longest term wins: " + terms);
        assertEquals(1, terms.stream().filter("suci:CreditRisk"::equals).count(), "'Credit risk outside' counts; the one inside 'Counterparty credit risk' does not");

        var amounts = by.get(Extract.Kind.AMOUNT).stream().map(e -> e.value().toString()).toList();
        assertTrue(amounts.contains("{amount=50000000, currency=EUR}"), amounts.toString());
        assertTrue(amounts.contains("{amount=1500000000, currency=USD}"));
        assertTrue(amounts.contains("{amount=25000000, currency=EUR}"));
        assertTrue(amounts.contains("{amount=10000000, currency=EUR}"));

        var lei = r.extracts().stream().filter(e -> "HWUPKR0MPOU8FGXBT394".equals(e.value())).findFirst().orElseThrow();
        assertEquals("HWUPKR0MPOU8FGXBT394", POLICY.substring(lei.start(), lei.end()), "spans point into the text");
    }

    @Test
    void theSameDocumentGivesTheSameResultEveryTime() {
        var a = tier1.extract(POLICY);
        var b = Tier1.standard(null, null).extract(POLICY);
        assertEquals(a, b);
        assertEquals(a.extracts().toString(), b.extracts().toString());
    }

    @Test
    void otherFormatsAndBadTextAreSkippedWithTheReason() {
        assertEquals("there is no text reader for image/png", texts.read(new byte[] {1}, "image/png").skipped());
        assertEquals("the document has no type", texts.read(new byte[] {'x'}, null).skipped());
        assertEquals("the document is not UTF-8 text", texts.read(new byte[] {(byte) 0xE9, 'x'}, "text/plain").skipped());
        assertEquals(" x", texts.read("\uFEFFx".getBytes(StandardCharsets.UTF_8), "text/plain").text(), "the mark becomes a space: offsets stay");
        var open = tier1.extract("---\ntitle: x\nno end\n");
        assertTrue(open.warnings().getFirst().contains("not closed"));
    }

    @Test
    void fastEnoughForTheDock() {
        String page = POLICY.repeat(3);                                  // about a page of policy text
        for (int i = 0; i < 300; i++) {
            tier1.extract(page);
        }
        int n = 3000;
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            tier1.extract(page);
        }
        double perSecond = n / ((System.nanoTime() - t0) / 1e9);
        System.out.printf("Tier 1: %.0f pages/s on one thread%n", perSecond);
        assertTrue(perSecond > 500, "Tier 1 at " + perSecond + " pages/s");
        int cores = Runtime.getRuntime().availableProcessors();
        long t1 = System.nanoTime();
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (int w = 0; w < cores; w++) {
                pool.submit(() -> {
                    for (int i = 0; i < n; i++) {
                        tier1.extract(page);
                    }
                });
            }
        }
        System.out.printf("Tier 1: %.0f pages/s on %d cores (virtual threads)%n", cores * n / ((System.nanoTime() - t1) / 1e9), cores);
    }
}
