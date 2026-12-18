// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core;

/** A Call Number that is not well formed. */
public final class CallNumberException extends IllegalArgumentException {
    public CallNumberException(String message) {
        super(message);
    }
}
