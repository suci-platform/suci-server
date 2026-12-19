// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.lake;

/** The lake could not write or read an Edition. */
public class LakeEditionException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public LakeEditionException(String message) {
        super(message);
    }

    public LakeEditionException(String message, Throwable cause) {
        super(message, cause);
    }
}
