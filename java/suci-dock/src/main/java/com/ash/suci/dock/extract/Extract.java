// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.extract;

/**
 * One thing found in a document: its kind, a label (a front-matter key, an identifier scheme, a term's concept, a currency), a value
 * (a string, number, list or map: plain JSON), and where it is ({@code start}..{@code end}, character offsets into the text, reported
 * as an RFC 5147 fragment {@code char=start,end}).
 */
public record Extract(Kind kind, String label, Object value, int start, int end) {

    public enum Kind { FRONTMATTER, TABLE, IDENTIFIER, TERM, AMOUNT }

    public String spanRef() {
        return "char=" + start + "," + end;
    }
}
