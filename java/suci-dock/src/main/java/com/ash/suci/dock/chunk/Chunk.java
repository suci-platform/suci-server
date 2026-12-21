// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.chunk;

/**
 * One passage of a document. {@code start} and {@code end} are Java char offsets into the text Tier 1 read, the unit extracts use, so an
 * extract belongs to the chunks its span overlaps.
 *
 * @param heading the headings above it, "A › B", or empty
 * @param words   the words of {@code text}, as {@link Words} counts them
 * @param text    the passage; for the later parts of a long table, the table's header and then the span
 * @param sha256  of {@code text} in UTF-8, lower-case hex
 */
public record Chunk(int ordinal, Kind kind, String heading, int start, int end, int words, String text, String sha256) {

    public enum Kind { TEXT, TABLE }

    /** The span as extracts write it. */
    public String spanRef() {
        return "char=" + start + "," + end;
    }
}
