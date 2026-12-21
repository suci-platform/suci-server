// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.extract;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The one way from an Edition's bytes to its text: every tier, the facts, the index and MCP read the same characters, so a span
 * ({@code char=start,end}) means the same place in all of them. Text formats are UTF-8, read strictly; a PDF gives its text layer
 * ({@link PdfText}). What cannot be read comes back with the reason, never as an error: the document stays in the library as it is.
 */
public final class DocumentText {

    /**
     * A document's text, or why there is none ({@code skipped}). For a PDF, {@code pageEnds} says where each page ends in the text (the
     * next one starts there) and {@code blankPages} how many have no text layer.
     */
    public record Read(String text, String skipped, String extractor, List<Integer> pageEnds, int blankPages) {

        static Read text(String text) {
            return new Read(text, null, Tier1.EXTRACTOR, List.of(), 0);
        }

        static Read skipped(String why) {
            return new Read(null, why, Tier1.EXTRACTOR, List.of(), 0);
        }

        public boolean isSkipped() {
            return skipped != null;
        }

        /** Each page's place in the text: {@code page=2;char=1840,3702}. */
        public List<String> pages() {
            List<String> out = new ArrayList<>(pageEnds.size());
            int from = 0;
            for (int end : pageEnds) {
                out.add("page=" + (out.size() + 1) + ";char=" + from + "," + end);
                from = end;
            }
            return out;
        }
    }

    private final PdfText pdf;

    public DocumentText(PdfText pdf) {
        this.pdf = pdf;
    }

    public Read read(byte[] document, String contentType) {
        String t = type(contentType);
        if (t.equals("application/pdf")) {
            return pdf.read(document);
        }
        if (!isText(t)) {
            return Read.skipped(t.isEmpty() ? "the document has no type" : "there is no text reader for " + t);
        }
        return utf8(document).map(Read::text).orElseGet(() -> Read.skipped("the document is not UTF-8 text"));
    }

    /** Whether {@link #read} has a reader for this content type. */
    public static boolean reads(String contentType) {
        String t = type(contentType);
        return t.equals("application/pdf") || isText(t);
    }

    private static String type(String contentType) {
        return contentType == null ? "" : contentType.toLowerCase(Locale.ROOT).split(";", 2)[0].strip();
    }

    private static boolean isText(String t) {
        return t.startsWith("text/") || t.equals("application/json") || t.equals("application/yaml") || t.equals("application/x-yaml")
                || t.equals("application/markdown");
    }

    /** Bytes as strict UTF-8; empty when they are not. */
    public static Optional<String> utf8(byte[] document) {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(document)).toString();
        } catch (CharacterCodingException e) {
            return Optional.empty();
        }
        if (text.startsWith("\uFEFF")) {
            text = " " + text.substring(1);                          // keep offsets: the mark becomes a space
        }
        return Optional.of(text);
    }
}
