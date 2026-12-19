// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.spi;

import java.time.Duration;
import java.util.Optional;

/** A provider failed to answer. The message never quotes the request or the answer. */
public final class ProviderException extends Exception {

    private static final long serialVersionUID = 1L;

    /** TIMEOUT and UNAVAILABLE may succeed when tried again; REJECTED will not (a bad request, a wrong key, an unknown model). */
    public enum Kind {
        TIMEOUT, UNAVAILABLE, REJECTED
    }

    private final Kind kind;
    private final transient Duration retryAfter;

    public ProviderException(Kind kind, String message, Duration retryAfter, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.retryAfter = retryAfter;
    }

    public ProviderException(Kind kind, String message) {
        this(kind, message, null, null);
    }

    public Kind kind() {
        return kind;
    }

    /** What the provider asked for in Retry-After, if anything. */
    public Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }

    public boolean retryable() {
        return kind != Kind.REJECTED;
    }
}
