// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.chunk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The detector's calibration on the exam corpus (S13 ruling): no French or German document released as English, at least 95% of the English ones
 * released; and it fails closed on short, non-Latin or mixed text.
 */
class LanguageCheckTest {

    static final Path CORPUS = Path.of("..", "suci-eval", "exams", "corpus").toAbsolutePath().normalize();

    static List<Path> files(String dir) throws Exception {
        try (Stream<Path> s = Files.walk(CORPUS.resolve(dir))) {
            return s.filter(Files::isRegularFile).sorted().toList();
        }
    }

    static long released(List<Path> files) throws Exception {
        long n = 0;
        for (Path f : files) {
            if (LanguageCheck.ofDocument(Files.readString(f, StandardCharsets.UTF_8)).english()) {
                n++;
            }
        }
        return n;
    }

    @Test
    void noFrenchOrGermanIsReleasedAndAtLeast95PercentOfTheEnglishIs() throws Exception {
        List<Path> fr = files("generated/fr"), de = files("generated/de"), en = files("generated/en"), bank = files("bank-of-example");
        assertEquals(60, fr.size());
        assertEquals(60, de.size());
        assertEquals(0, released(fr), "French released as English");
        assertEquals(0, released(de), "German released as English");
        long english = released(en) + released(bank);
        int all = en.size() + bank.size();
        assertEquals(60, released(en));
        assertEquals(73, english, "the calibration figure stated in LIMITS");
        assertTrue(english >= Math.ceil(0.95 * all), english + " of " + all);
    }

    @Test
    void itFailsClosed() {
        assertFalse(LanguageCheck.of("The bank caps the facility.").english(), "too short");
        assertFalse(LanguageCheck.of("Банк ограничивает кредит на сумму в пять миллионов евро для этого клиента, и комитет проверяет это каждый квартал "
                + "the of and to in").english(), "not Latin");
        String en = "At Ostragate Savings, the share of a limit an excess may reach before the committee decides must stay below the figure set by the board.";
        assertTrue(LanguageCheck.of(en).english());
        assertEquals("und", LanguageCheck.of("Die Bank begrenzt die Fazilität auf 5 Millionen Euro, und der Ausschuss prüft das jedes Quartal mit den Zahlen "
                + "der Abteilung für die Risiken.").language());
        // a short passage takes the document's verdict
        LanguageCheck.Verdict doc = LanguageCheck.ofDocument("---\nlang: \n---\n" + en);
        assertTrue(LanguageCheck.english("Reported each day.", doc));
        assertFalse(LanguageCheck.english("Reported each day.", LanguageCheck.of("Trop court.")));
    }
}
