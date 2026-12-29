// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import java.time.Duration;
import java.util.Optional;

/** A run held because no APPROVED card matches the model (Sprint 12): it waits and is tried again, and never counts as a failed attempt. */
public final class ModelHeld extends RuntimeException {
    private static final long serialVersionUID = 1L;
    /** What every held sentence starts with: how the Dock tells a held run from a failed one. */
    public static final String PREFIX = "Held: ";

    private final Duration retryAfter;

    public ModelHeld(String sentence, Duration retryAfter) {
        super(sentence);
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }

    /** The hold among an exception's causes, if it is one. */
    public static Optional<ModelHeld> find(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ModelHeld h) {
                return Optional.of(h);
            }
        }
        return Optional.empty();
    }
}
