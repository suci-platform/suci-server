// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class WindowsTest {

    private static String words(int n, String prefix) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) {
            b.append(i == 0 ? "" : " ").append(prefix).append(i);
        }
        return b.toString();
    }

    @Test
    void wordsAreCountedAsTheWorkersSplitterDoes() {
        assertEquals(3, Windows.words("state-of-the-art, x"), "a hyphenated run is one word; each punctuation mark is one");
        assertEquals(4, Windows.words("snake_case. Zoë Ångström"), "a Unicode letter is a letter");
        assertEquals(0, Windows.words("  \n\t "));
    }

    @Test
    void paragraphsArePackedWholeAndNeverCutWhenTheyFit() {
        String doc = words(30, "a") + "\n\n" + words(30, "b") + "\n\n" + words(30, "c") + "\n \n\n" + words(5, "d");
        List<Windows.Window> w = Windows.cut(doc, 64);
        assertEquals(List.of(60, 35), w.stream().map(Windows.Window::words).toList(), "a b | c d: a paragraph moves whole to the next window");
        for (var x : w) {
            assertEquals(x.text(), doc.substring(x.start(), x.end()), "a window is the document's own text");
            assertTrue(x.words() <= 64);
        }
    }

    @Test
    void aParagraphLongerThanAWindowIsCutAfterItsMaxthWord() {
        String doc = words(100, "w");
        List<Windows.Window> w = Windows.cut(doc, 40);
        assertEquals(List.of(40, 40, 20), w.stream().map(Windows.Window::words).toList());
        assertEquals(doc.substring(0, w.get(0).end()), w.get(0).text());
        assertEquals("w0", w.get(0).text().substring(0, 2));
        assertTrue(w.get(1).text().startsWith("w40"));
    }

    @Test
    void theSameTextAlwaysGivesTheSameWindowsAndNoTextIsLost() {
        StringBuilder b = new StringBuilder("# Title\n\n");
        for (int p = 0; p < 40; p++) {
            b.append(words(37 + p % 11, "p" + p + "_")).append(p % 3 == 0 ? "\r\n\r\n" : "\n\n");
        }
        String doc = b.toString();
        List<Windows.Window> a = Windows.cut(doc, 384), c = Windows.cut(doc, 384);
        assertEquals(a, c);
        int total = 0, end = 0;
        for (var x : a) {
            assertTrue(x.words() <= 384 && x.start() >= end, "ordered, not overlapping");
            end = x.end();
            total += x.words();
        }
        assertEquals(Windows.words(doc), total);
    }

    @Test
    void anEmptyDocumentHasNoWindows() {
        assertTrue(Windows.cut("  \n\n \n", 384).isEmpty());
    }
}
