// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

/**
 * A refusal from Shelves, in one plain sentence, with the kind the API maps to a status. {@link Kind#NOT_FOUND} is the one answer for a Shelf
 * or a node the caller cannot see and for one that does not exist (404, never 403): the sentence never says which.
 */
public final class ShelfException extends RuntimeException {

    /** What kind of refusal, for the HTTP status: 404, 403, 400, 409. */
    public enum Kind {
        NOT_FOUND, FORBIDDEN, INVALID, CONFLICT
    }

    private final Kind kind;

    public ShelfException(Kind kind, String sentence) {
        super(sentence);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }

    static ShelfException noShelf(Object id) {
        return new ShelfException(Kind.NOT_FOUND, "There is no shelf " + id + ".");
    }

    static ShelfException noNode(Object callNumber) {
        return new ShelfException(Kind.NOT_FOUND, "There is no node " + callNumber + ".");
    }

    static ShelfException invalid(String sentence) {
        return new ShelfException(Kind.INVALID, sentence);
    }

    static ShelfException forbidden(String sentence) {
        return new ShelfException(Kind.FORBIDDEN, sentence);
    }
}
