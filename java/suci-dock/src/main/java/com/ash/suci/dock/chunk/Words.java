// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.chunk;

/**
 * Sūci's own word count: the same on every JDK, so chunks are too (character classes and {@code BreakIterator} follow the JDK's Unicode
 * version). A word is a run of characters between spaces; every {@value #LONG} characters of a longer run count as another word, and each
 * Chinese, Japanese or Korean character is a word, so the count follows the tokens a model sees.
 */
final class Words {

    static final int LONG = 20;

    private Words() {
    }

    static boolean space(char c) {
        return c <= ' ' || c == '\u0085' || c == '\u00a0' || c >= '\u2000' && c <= '\u200b' || c == '\u2028' || c == '\u2029' || c == '\u202f'
                || c == '\u205f' || c == '\u3000' || c == '\ufeff';
    }

    private static boolean ideograph(int cp) {
        return cp >= 0x2e80 && cp <= 0x9fff || cp >= 0xac00 && cp <= 0xd7af || cp >= 0xf900 && cp <= 0xfaff || cp >= 0x20000 && cp <= 0x3ffff;
    }

    /** The end of the word that starts at {@code i} (not a space), within {@code end}; never inside a surrogate pair. */
    static int next(String s, int i, int end) {
        int cp = s.codePointAt(i);
        int j = i + Character.charCount(cp);
        if (ideograph(cp)) {
            return Math.min(j, end);
        }
        while (j < end && j - i < LONG && !space(s.charAt(j))) {
            cp = s.codePointAt(j);
            if (ideograph(cp)) {
                break;
            }
            j += Character.charCount(cp);
        }
        return Math.min(j, end);
    }

    static int skipSpaces(String s, int i, int end) {
        int j = i;
        while (j < end && space(s.charAt(j))) {
            j++;
        }
        return j;
    }

    static int count(String s, int start, int end) {
        int n = 0;
        for (int i = skipSpaces(s, start, end); i < end; i = skipSpaces(s, next(s, i, end), end)) {
            n++;
        }
        return n;
    }
}
