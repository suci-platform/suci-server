// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.lake;

/**
 * The lake could not be read just now (a file system or network error, a file still being written by another node): no evidence that
 * anything was changed, so worth trying again. A file that reads but differs from its record is a {@link LakeEditionException}.
 */
public final class LakeUnreadable extends LakeEditionException {
    private static final long serialVersionUID = 1L;

    public LakeUnreadable(String message, Throwable cause) {
        super(message, cause);
    }

    /** Whether a failure came from input or output, however deeply a library wrapped it. */
    static boolean io(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof java.io.IOException) {
                return true;
            }
        }
        return false;
    }
}
