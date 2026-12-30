// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

/**
 * A refusal, in one sentence. NOT_FOUND is also the answer for what the caller may not see (a hidden task, a run without ripple.oversee, a
 * Volume outside their read): the same sentence as for one that does not exist, never a 403.
 */
public final class RippleException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** How the API answers: 404, 403 (only for what the caller can already see) or 409/400. */
    public enum Kind {
        NOT_FOUND, FORBIDDEN, INVALID
    }

    private final Kind kind;

    public RippleException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }

    static RippleException noTask() {
        return new RippleException(Kind.NOT_FOUND, "There is no such task.");
    }

    static RippleException noRun() {
        return new RippleException(Kind.NOT_FOUND, "There is no such ripple.");
    }

    static RippleException noEdition() {
        return new RippleException(Kind.NOT_FOUND, "There is no such Edition.");
    }

    static RippleException noVolume() {
        return new RippleException(Kind.NOT_FOUND, "There is no such Volume.");
    }

    static RippleException noNotice() {
        return new RippleException(Kind.NOT_FOUND, "There is no such notice.");
    }
}
