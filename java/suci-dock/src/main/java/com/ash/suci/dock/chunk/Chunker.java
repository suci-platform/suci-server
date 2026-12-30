// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.chunk;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Splits a document's text into passages for search (Sprint 11, §1): the same text always gives the same chunks, on any JDK, node or number
 * of workers. It follows Markdown's structure, and plain text is Markdown without any.
 *
 * <ul>
 *   <li><b>No overlap, no hole.</b> The spans follow one another from the end of the front matter (which is not chunked) to the end of the text.
 *   <li><b>Headings</b> ({@code #} to {@code ######}) begin a chunk and give it its heading path. A heading with nothing under it goes with what follows.
 *   <li><b>Tables</b> are chunks of their own. A long one is cut between rows, and each later part repeats the header in its text, not in its span.
 *   <li><b>Paragraphs, list items and code blocks</b> are packed up to {@value #TARGET} words. One longer than {@value #MAX} is cut at a sentence
 *       (code: a line), else at a word.
 * </ul>
 * A change to these rules, or to {@link Words}, is a new {@link #VERSION}.
 */
public final class Chunker {

    public static final String VERSION = "1";
    public static final int TARGET = 200;
    public static final int MAX = 320;
    static final int HEADING_CHARS = 200;

    private final String text;
    private final List<Chunk> out = new ArrayList<>();
    private final String[] path = new String[6];
    private int open;                       // where the chunk being packed starts
    private int packed;                     // its words
    private boolean body;                   // it holds more than headings

    private Chunker(String text) {
        this.text = text;
    }

    /** The chunks of {@code text}, in order; none for a text of spaces only. */
    public static List<Chunk> chunks(String text) {
        Chunker c = new Chunker(text);
        c.run(bodyStart(text));
        return List.copyOf(c.out);
    }

    /** One hash over every chunk's place, kind, heading and text: equal for two runs that agree. */
    public static String sha256(List<Chunk> chunks) {
        MessageDigest d = digest();
        for (Chunk c : chunks) {
            byte[] h = c.heading().getBytes(StandardCharsets.UTF_8);
            d.update(ByteBuffer.allocate(24 + h.length).putInt(c.ordinal()).putInt(c.kind() == Chunk.Kind.TABLE ? 1 : 0).putInt(c.start()).putInt(c.end())
                    .putInt(c.words()).putInt(h.length).put(h).array());
            d.update(HexFormat.of().parseHex(c.sha256()));
        }
        return HexFormat.of().formatHex(d.digest());
    }

    // --------------------------------------------------------------------------------------------------------------------------- structure

    private void run(int from) {
        int end = text.length();
        open = from;
        int i = from;
        while (i < end) {
            int next = lineEnd(i);
            if (blank(i, next)) {
                i = next;                                            // blank lines go with what is before them
                continue;
            }
            int level = headingLevel(i, next);
            if (level > 0) {
                if (body) {
                    flush(i);
                }
                heading(level, i, next);
                block(i, next, false, false);
                i = next;
            } else if (fence(i) != 0) {
                int stop = fenceEnd(i, next);
                block(i, stop, true, true);
                i = stop;
            } else if (table(i, next)) {
                i = tableChunks(i, next);
            } else {
                int stop = next;
                while (stop < end) {
                    int n = lineEnd(stop);
                    if (blank(stop, n) || headingLevel(stop, n) > 0 || fence(stop) != 0 || listItem(stop, n) || table(stop, n)) {
                        break;
                    }
                    stop = n;
                }
                block(i, stop, false, true);
                i = stop;
            }
        }
        flush(end);
    }

    /** Adds a block to the chunk being packed, or starts a new one with it; one too long for any chunk is cut. */
    private void block(int start, int stop, boolean code, boolean content) {
        int words = Words.count(text, start, stop);
        if (body && packed + words > TARGET) {
            flush(start);
        }
        packed += words;
        body |= content;
        if (packed > MAX) {
            cut(stop, code);
        }
    }

    /** Emits full pieces of the open chunk, which ends at {@code stop}, until what is left fits. */
    private void cut(int stop, boolean code) {
        while (packed > MAX) {
            int n = 0;
            int best = -1;
            int bestWords = 0;
            int last = open;
            for (int i = Words.skipSpaces(text, open, stop); i < stop && n < MAX; ) {
                int e = Words.next(text, i, stop);
                int after = Words.skipSpaces(text, e, stop);
                n++;
                if (n == TARGET) {
                    last = after;
                }
                if (n >= TARGET / 2 && (code ? lineBreak(e, after) : sentence(e, after)) && (n <= TARGET || best < 0)) {
                    best = after;                                    // the last one up to the target, else the first one after it
                    bestWords = n;
                }
                i = after;
            }
            int at = best < 0 ? last : best;
            int w = best < 0 ? TARGET : bestWords;
            emit(Chunk.Kind.TEXT, open, at, "");
            open = at;
            packed -= w;
        }
    }

    private boolean lineBreak(int e, int after) {
        return text.substring(e, after).indexOf('\n') >= 0;
    }

    private boolean sentence(int e, int after) {
        int i = e - 1;
        while (i > open && "\"')]*_\u201d\u2019\u00bb".indexOf(text.charAt(i)) >= 0) {
            i--;
        }
        char c = text.charAt(i);
        return after > e && (c == '.' || c == '!' || c == '?') || c == '\u3002' || c == '\uff01' || c == '\uff1f';
    }

    private void flush(int at) {
        if (packed > 0) {
            emit(Chunk.Kind.TEXT, open, at, "");
            open = at;
        }
        packed = 0;
        body = false;
    }

    private void emit(Chunk.Kind kind, int start, int end, String header) {
        String t = header + text.substring(start, end);
        out.add(new Chunk(out.size(), kind, headingPath(), start, end, Words.count(t, 0, t.length()), t,
                HexFormat.of().formatHex(digest().digest(t.getBytes(StandardCharsets.UTF_8)))));
    }

    // ------------------------------------------------------------------------------------------------------------------------------ tables

    /** Makes the chunks of the table whose header is the line {@code i}; returns where the text goes on. */
    private int tableChunks(int i, int next) {
        if (body) {
            flush(i);
        }
        int rows = lineEnd(next);
        String header = text.substring(i, rows);
        int headerWords = Words.count(text, i, rows);
        boolean repeat = headerWords <= TARGET / 2;
        int first = out.size();
        int words = packed + headerWords;                            // headings waiting for their text come with the first part
        int start = open;
        int stop = rows;
        while (stop < text.length()) {
            int n = lineEnd(stop);
            if (blank(stop, n) || text.substring(stop, n).indexOf('|') < 0) {
                break;
            }
            int w = Words.count(text, stop, n);
            if (words + w > TARGET && stop > rows) {
                part(start, stop, out.size() > first && repeat ? header : "");
                start = stop;
                words = repeat ? headerWords : 0;
            }
            words += w;
            stop = n;
        }
        int end = stop;
        while (end < text.length() && blank(end, lineEnd(end))) {
            end = lineEnd(end);                                      // the blank lines under it
        }
        part(start, end, out.size() > first && repeat ? header : "");
        open = end;
        packed = 0;
        body = false;
        return end;
    }

    /** One part of a table; a part over the maximum (a single huge row) is cut at words, without the header. */
    private void part(int start, int end, String header) {
        if (Words.count(header, 0, header.length()) + Words.count(text, start, end) <= MAX) {
            emit(Chunk.Kind.TABLE, start, end, header);
            return;
        }
        int from = start;
        int n = 0;
        for (int i = Words.skipSpaces(text, start, end); i < end; ) {
            i = Words.skipSpaces(text, Words.next(text, i, end), end);
            if (++n == TARGET && i < end) {
                emit(Chunk.Kind.TABLE, from, i, "");
                from = i;
                n = 0;
            }
        }
        emit(Chunk.Kind.TABLE, from, end, "");
    }

    private boolean table(int i, int next) {
        if (next >= text.length() || text.substring(i, next).indexOf('|') < 0) {
            return false;
        }
        boolean dash = false;
        for (int j = next, e = lineEnd(next); j < e; j++) {
            char c = text.charAt(j);
            if (c == '-') {
                dash = true;
            } else if (c != '|' && c != ':' && !Words.space(c)) {
                return false;
            }
        }
        return dash;
    }

    // ------------------------------------------------------------------------------------------------------------------------------- lines

    /** Where the front matter ends, by Tier 1's rule; 0 when there is none, or it is never closed. */
    public static int bodyStart(String text) {
        if (!(text.startsWith("---\n") || text.startsWith("---\r\n"))) {
            return 0;
        }
        for (int i = text.indexOf('\n') + 1; i < text.length(); ) {
            int n = text.indexOf('\n', i);
            int e = n < 0 ? text.length() : n + 1;
            if ((text.startsWith("---", i) || text.startsWith("...", i)) && Words.skipSpaces(text, i + 3, e) == e) {
                return e;
            }
            i = e;
        }
        return 0;
    }

    /** The title the front matter gives, or none: it is not part of any passage, and search looks for it in the first one. */
    public static String title(String text) {
        for (String line : text.substring(0, bodyStart(text)).split("\n")) {
            if (line.startsWith("title:")) {
                return line.substring(6).strip();
            }
        }
        return "";
    }

    /**
     * ISO 639-2 codes that have a two-letter ISO 639-1 code, to it: the terminology codes ({@code eng}, {@code fra}, {@code deu}) from the JDK's
     * table, and the bibliographic ones that differ ({@code fre}, {@code ger}). Read-only after the class loads.
     */
    private static final java.util.Map<String, String> TWO_LETTERS = twoLetters();

    private static java.util.Map<String, String> twoLetters() {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        for (String two : java.util.Locale.getISOLanguages()) {
            try {
                java.util.Locale l = java.util.Locale.of(two);
                String three = l.getISO3Language();
                if (three.length() == 3) {
                    // the current code, whichever spelling the JDK lists first (ji and yi, iw and he, in and id)
                    m.putIfAbsent(three, l.getLanguage());
                }
            } catch (java.util.MissingResourceException e) {
                // a language with no three-letter code: nothing to map
            }
        }
        String[] bibliographic = {"alb", "sq", "arm", "hy", "baq", "eu", "bur", "my", "chi", "zh", "cze", "cs", "dut", "nl", "fre", "fr", "geo", "ka",
                "ger", "de", "gre", "el", "ice", "is", "mac", "mk", "mao", "mi", "may", "ms", "per", "fa", "rum", "ro", "slo", "sk", "tib", "bo", "wel", "cy"};
        for (int i = 0; i < bibliographic.length; i += 2) {
            m.putIfAbsent(bibliographic[i], bibliographic[i + 1]);
        }
        return java.util.Map.copyOf(m);
    }

    /**
     * The language the front matter gives ({@code lang: fr-CA} is {@code fr}; {@code lang: eng} is {@code en}, a three-letter code being kept
     * only when there is no two-letter one), or {@code und}: it is never guessed.
     */
    public static String language(String text) {
        for (String line : text.substring(0, bodyStart(text)).split("\n")) {
            if (line.startsWith("lang:") || line.startsWith("language:")) {
                String v = line.substring(line.indexOf(':') + 1).strip().replace("\"", "").replace("'", "");
                int n = 0;
                while (n < v.length() && (v.charAt(n) >= 'a' && v.charAt(n) <= 'z' || v.charAt(n) >= 'A' && v.charAt(n) <= 'Z')) {
                    n++;
                }
                if ((n == 2 || n == 3) && (n == v.length() || "-_ #".indexOf(v.charAt(n)) >= 0)) {
                    String code = v.substring(0, n).toLowerCase(java.util.Locale.ROOT);
                    return n == 3 ? TWO_LETTERS.getOrDefault(code, code) : code;
                }
            }
        }
        return "und";
    }

    /** The start of the next line, or the end of the text. */
    private int lineEnd(int i) {
        int n = text.indexOf('\n', i);
        return n < 0 ? text.length() : n + 1;
    }

    private boolean blank(int i, int next) {
        return Words.skipSpaces(text, i, next) == next;
    }

    /** The first character that is not one of at most three leading spaces. */
    private int indent(int i) {
        int j = i;
        while (j < text.length() && j - i < 3 && text.charAt(j) == ' ') {
            j++;
        }
        return j;
    }

    private int headingLevel(int i, int next) {
        int j = indent(i);
        int k = j;
        while (k < next && text.charAt(k) == '#') {
            k++;
        }
        return k > j && k - j <= 6 && (k == next || Words.space(text.charAt(k))) ? k - j : 0;
    }

    private void heading(int level, int i, int next) {
        int s = Words.skipSpaces(text, indent(i) + level, next);
        int e = trim(s, next);
        int h = e;
        while (h > s && text.charAt(h - 1) == '#') {
            h--;
        }
        if (h < e && (h == s || Words.space(text.charAt(h - 1)))) {
            e = trim(s, h);                                          // "## Title ##"
        }
        if (e - s > HEADING_CHARS) {
            e = s + HEADING_CHARS - (Character.isHighSurrogate(text.charAt(s + HEADING_CHARS - 1)) ? 1 : 0);
        }
        path[level - 1] = text.substring(s, e);
        for (int l = level; l < 6; l++) {
            path[l] = null;
        }
    }

    private int trim(int s, int end) {
        int e = end;
        while (e > s && Words.space(text.charAt(e - 1))) {
            e--;
        }
        return e;
    }

    private String headingPath() {
        StringBuilder b = new StringBuilder();
        for (String p : path) {
            if (p != null && !p.isEmpty()) {
                b.append(b.isEmpty() ? "" : " \u203a ").append(p);
            }
        }
        return b.toString();
    }

    /** The character of the code fence that starts the line, or 0. */
    private char fence(int i) {
        int j = indent(i);
        return text.startsWith("```", j) ? '`' : text.startsWith("~~~", j) ? '~' : 0;
    }

    private int fenceEnd(int i, int next) {
        String mark = String.valueOf(fence(i)).repeat(3);
        for (int l = next; l < text.length(); ) {
            int n = lineEnd(l);
            int j = indent(l);
            if (text.startsWith(mark, j)) {
                while (j < n && text.charAt(j) == mark.charAt(0)) {
                    j++;
                }
                if (Words.skipSpaces(text, j, n) == n) {
                    return n;
                }
            }
            l = n;
        }
        return text.length();                                        // never closed: code to the end, as Markdown has it
    }

    private boolean listItem(int i, int next) {
        int j = Words.skipSpaces(text, i, next);
        int k = j;
        while (k < next && k - j < 9 && text.charAt(k) >= '0' && text.charAt(k) <= '9') {
            k++;
        }
        boolean mark = k > j ? k < next && ".)".indexOf(text.charAt(k)) >= 0 : k < next && "-*+".indexOf(text.charAt(k)) >= 0;
        return mark && k + 1 < next && Words.space(text.charAt(k + 1));
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this Java runtime", e);
        }
    }
}
