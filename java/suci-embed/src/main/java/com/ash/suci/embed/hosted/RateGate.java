// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed.hosted;

import com.ash.suci.embed.Embedder;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * Sūci's own caps on a hosted endpoint (design §4), enforced before the provider's: requests and tokens per minute, tokens per day. A fifth of each
 * cap is kept for queries and passages can never take it, so a backlog of publishing (a hidden one included) cannot use up what a reader's query
 * needs, and cannot be inferred from a reader's meaning lane failing (design §6).
 *
 * <p>Tokens are estimated before a request (Sūci runs no provider's tokenizer: {@link #estimate} counts characters) and settled with the
 * provider's own count after it. The minute is a fixed window from its first request; the day is the UTC day.
 *
 * <p>Thread-safe: the counters change together, so every method holds the gate's lock (no shared state can be made immutable here, and a
 * volatile cannot keep three counters consistent). The lock is held for arithmetic only, never across a request.
 */
public final class RateGate {

    /**
     * @param requestsPerMinute at least 1
     * @param tokensPerMinute   at least 1
     * @param tokensPerDay      0 for no daily cap
     */
    public record Caps(int requestsPerMinute, long tokensPerMinute, long tokensPerDay) {
        public Caps {
            if (requestsPerMinute < 1 || tokensPerMinute < 1 || tokensPerDay < 0) {
                throw new IllegalArgumentException("A hosted endpoint's caps are positive numbers.");
            }
        }

        /** The design's defaults: 300 requests and 1,000,000 tokens a minute, no daily cap. */
        public static final Caps DEFAULT = new Caps(300, 1_000_000, 0);
    }

    private static final Duration MINUTE = Duration.ofMinutes(1);

    private final Caps caps;
    private final InstantSource clock;
    private final Object lock = new Object();
    // guarded by lock
    private Instant minuteFrom;
    private int requests;
    private long minuteTokens;
    private LocalDate day;
    private long dayTokens;

    public RateGate(Caps caps, InstantSource clock) {
        this.caps = caps;
        this.clock = clock;
    }

    /** A request's tokens before it is sent: a third of its characters, rounded up, at least one a text. */
    public static long estimate(int characters, int texts) {
        return Math.max(texts, (characters + 2L) / 3);
    }

    /**
     * Takes one request and {@code tokens} from the share of {@code kind}, or refuses with the wait until the window that is full opens again.
     *
     * @throws Embedder.Unavailable when the share is used (with its retryAfter)
     * @throws Embedder.Refused     when one request is larger than the share could ever hold
     */
    public void take(Embedder.Kind kind, long tokens) {
        synchronized (lock) {
            Instant now = clock.instant();
            roll(now);
            int requestShare = share(caps.requestsPerMinute(), kind);
            long tokenShare = share(caps.tokensPerMinute(), kind);
            long dayShare = caps.tokensPerDay() == 0 ? Long.MAX_VALUE : share(caps.tokensPerDay(), kind);
            if (tokens > tokenShare || tokens > dayShare) {
                throw new Embedder.Refused("one request to the hosted endpoint would be larger than its cap of tokens");
            }
            if (requests + 1 > requestShare || minuteTokens + tokens > tokenShare) {
                throw new Embedder.Unavailable("Sūci's cap on requests to the hosted endpoint is used for this minute.", Duration.between(now,
                        minuteFrom.plus(MINUTE)));
            }
            if (dayTokens + tokens > dayShare) {
                Instant midnight = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
                throw new Embedder.Unavailable("Sūci's daily cap on tokens sent to the hosted endpoint is used.", Duration.between(now, midnight));
            }
            requests++;
            minuteTokens += tokens;
            dayTokens += tokens;
        }
    }

    /** Puts right a request's estimate with the provider's count (which may be more or less); a count of 0 (none given) keeps the estimate. */
    public void settle(long estimated, long counted) {
        if (counted <= 0) {
            return;
        }
        synchronized (lock) {
            roll(clock.instant());
            minuteTokens = Math.max(0, minuteTokens + counted - estimated);
            dayTokens = Math.max(0, dayTokens + counted - estimated);
        }
    }

    /** Requests and tokens taken in this minute, and tokens today: for status. */
    public long[] used() {
        synchronized (lock) {
            roll(clock.instant());
            return new long[] {requests, minuteTokens, dayTokens};
        }
    }

    /** Passages may use four fifths of a cap; queries all of it, so the last fifth is always theirs. */
    static long share(long cap, Embedder.Kind kind) {
        return kind == Embedder.Kind.QUERY ? cap : cap - cap / 5;
    }

    static int share(int cap, Embedder.Kind kind) {
        return (int) share((long) cap, kind);
    }

    // holds lock
    private void roll(Instant now) {
        if (minuteFrom == null || !now.isBefore(minuteFrom.plus(MINUTE))) {
            minuteFrom = now;
            requests = 0;
            minuteTokens = 0;
        }
        LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        if (!today.equals(day)) {
            day = today;
            dayTokens = 0;
        }
    }
}
