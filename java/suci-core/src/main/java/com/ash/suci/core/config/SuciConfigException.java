// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.config;

/** A {@code suci.yaml} that cannot be used; the message names the key. */
public final class SuciConfigException extends IllegalArgumentException {
    public SuciConfigException(String message) {
        super(message);
    }
}
