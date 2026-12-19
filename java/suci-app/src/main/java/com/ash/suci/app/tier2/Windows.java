// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cuts a document into windows of at most {@code max} words, deterministically, in Java (the worker never decides where a window ends).
 *
 * <p>A word is what the worker's word splitter calls one: a run of letters, digits and underscores that may be joined by single hyphens or
 * underscores, or any other single non-space character ({@code \w+(?:[-_]\w+)*|\S}). The worker's tokenizer count is not on the wire (the
 * proto carries {@code max_tokens} only), so this count is the contract: the model's window is in the same words, since the worker takes
 * the first {@code max_tokens} of them. Paragraphs (separated by a blank line) are packed whole into a window while they fit; a paragraph
 * longer than a window is cut at the word boundary after its {@code max}th word. Windows never overlap and never reorder the text; a window is
 * the document's own text from its first word to its last, so an offset in a window plus the window's start is an offset in the document.
 */
public final class Windows {

    /** Named in the fingerprint: change it whenever the cutting rule changes. */
    public static final String VERSION = "1";

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}\\p{M}_]+(?:[-_][\\p{L}\\p{N}\\p{M}_]+)*|\\S");
    private static final Pattern BREAK = Pattern.compile("\\r?\\n[ \\t]*\\r?\\n(?:[ \\t]*\\r?\\n)*");

    private Windows() {
    }

    /** A window: {@code text} is {@code document[start, end)} in Java chars. */
    public record Window(int start, int end, String text, int words) {
    }

    public static int words(CharSequence s) {
        Matcher m = WORD.matcher(s);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    public static List<Window> cut(String document, int max) {
        if (max < 1) {
            throw new IllegalArgumentException("a window holds at least one word");
        }
        List<int[]> paragraphs = new ArrayList<>();           // start, end, words
        Matcher b = BREAK.matcher(document);
        int from = 0;
        while (b.find()) {
            addParagraph(document, from, b.start(), paragraphs);
            from = b.end();
        }
        addParagraph(document, from, document.length(), paragraphs);

        List<Window> out = new ArrayList<>();
        int ws = -1, we = -1, wn = 0;
        for (int[] p : paragraphs) {
            if (p[2] > max) {
                if (wn > 0) {
                    out.add(window(document, ws, we, wn));
                    wn = 0;
                }
                splitLong(document, p[0], p[1], max, out);
            } else if (wn > 0 && wn + p[2] > max) {
                out.add(window(document, ws, we, wn));
                ws = p[0];
                we = p[1];
                wn = p[2];
            } else {
                if (wn == 0) {
                    ws = p[0];
                }
                we = p[1];
                wn += p[2];
            }
        }
        if (wn > 0) {
            out.add(window(document, ws, we, wn));
        }
        return out;
    }

    private static void addParagraph(String d, int from, int to, List<int[]> out) {
        Matcher m = WORD.matcher(d).region(from, to);
        int first = -1, last = -1, n = 0;
        while (m.find()) {
            if (first < 0) {
                first = m.start();
            }
            last = m.end();
            n++;
        }
        if (n > 0) {
            out.add(new int[] {first, last, n});
        }
    }

    private static void splitLong(String d, int from, int to, int max, List<Window> out) {
        Matcher m = WORD.matcher(d).region(from, to);
        int first = -1, last = -1, n = 0;
        while (m.find()) {
            if (first < 0) {
                first = m.start();
            }
            last = m.end();
            if (++n == max) {
                out.add(window(d, first, last, n));
                first = -1;
                n = 0;
            }
        }
        if (n > 0) {
            out.add(window(d, first, last, n));
        }
    }

    private static Window window(String d, int start, int end, int words) {
        return new Window(start, end, d.substring(start, end), words);
    }
}
