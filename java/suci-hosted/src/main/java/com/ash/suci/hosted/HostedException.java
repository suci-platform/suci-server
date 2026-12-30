// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.hosted;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/**
 * A request to a hosted endpoint that gave no usable answer. The message is Sūci's own one sentence, with the HTTP status where there was one:
 * never the provider's error body (it can echo the input), never the key, never a header. The caller maps the kind to its own seam:
 * {@code Embedder.Unavailable} or {@code Refused}, or {@code ProviderException}'s kinds.
 */
public final class HostedException extends Exception {

    /** What happened, and so what the caller does next. */
    public enum Kind {
        /** The settings or a file they name cannot be used (start-up): the embedder or provider does not start. */
        CONFIG,
        /** Not reachable, or busy (429, 503, other 5xx): try later, after {@link #retryAfter()} when the provider says. */
        UNAVAILABLE,
        /** No answer in time (a deadline, or 408 and 504). */
        TIMEOUT,
        /** The key was refused (401, 403): never retried in a loop. */
        UNAUTHORIZED,
        /** Any other answer: another 4xx, a redirect (never followed), or a body that is not what the protocol says. Never retried. */
        REFUSED
    }

    private final Kind kind;
    private final int status;
    private final Duration retryAfter;

    /**
     * @param status     the HTTP status, or 0 when there was none
     * @param retryAfter the provider's Retry-After, or null
     * @param sentence   Sūci's one sentence
     */
    public HostedException(Kind kind, int status, Duration retryAfter, String sentence) {
        this(kind, status, retryAfter, sentence, null);
    }

    /** @param cause a transport failure (it carries no body and no key), or null */
    public HostedException(Kind kind, int status, Duration retryAfter, String sentence, Throwable cause) {
        super(sentence, cause);
        this.kind = kind;
        this.status = status;
        this.retryAfter = retryAfter;
    }

    public Kind kind() {
        return kind;
    }

    /** The HTTP status, or 0 when no answer came. */
    public int status() {
        return status;
    }

    /** How long the provider asked to be left alone, or null. */
    public Duration retryAfter() {
        return retryAfter;
    }

    /** The kind of an HTTP status that is not a success (design §4): 429 and 5xx try later, 401 and 403 are the key, 3xx and other 4xx refuse. */
    public static Kind kindOf(int status) {
        if (status >= 200 && status < 300) {
            throw new IllegalArgumentException("HTTP " + status + " is a success.");
        }
        return switch (status) {
            case 401, 403 -> Kind.UNAUTHORIZED;
            case 408, 504 -> Kind.TIMEOUT;
            case 429 -> Kind.UNAVAILABLE;
            default -> status >= 500 && status < 600 ? Kind.UNAVAILABLE : Kind.REFUSED;
        };
    }

    /** {@code Retry-After} in seconds or as an HTTP date, measured from {@code now}; null when absent or unreadable. Not capped here. */
    public static Duration retryAfter(String header, Instant now) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String v = header.strip();
        try {
            long s = Long.parseLong(v);
            return s < 0 ? null : Duration.ofSeconds(s);
        } catch (NumberFormatException e) {
            try {
                Duration d = Duration.between(now, ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                return d.isNegative() ? Duration.ZERO : d;
            } catch (RuntimeException unreadable) {
                return null;
            }
        }
    }
}
