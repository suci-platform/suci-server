// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records;

/**
 * A refused or failed records operation, in one sentence. {@link Kind#MISSING} is what a caller who may not see the thing hears, word for word
 * the answer for a thing that does not exist (a 404, never a 403).
 */
public final class RecordsException extends RuntimeException {

    /** How a door answers it. */
    public enum Kind {
        /** Not there, or not for this caller: the 404 of a missing thing. */
        MISSING,
        /** Refused by a rule the caller may know of (four eyes, three people, a hold, a ceiling): 409 or 422 at the door. */
        REFUSED,
        /** The request is malformed: 400. */
        INVALID,
        /** Storage or a dependency failed: 500 or 503, audited FAILED. */
        FAILED
    }

    private final Kind kind;

    public RecordsException(Kind kind, String sentence) {
        super(sentence);
        this.kind = kind;
    }

    public RecordsException(Kind kind, String sentence, Throwable cause) {
        super(sentence, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
