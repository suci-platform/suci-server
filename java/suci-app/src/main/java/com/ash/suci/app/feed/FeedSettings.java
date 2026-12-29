// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The change feed's settings ({@code suci.feed.*}). Retention is the owner's decision 2: 35 days by default, at least one day (the prune function
 * refuses less).
 */
@Component
public class FeedSettings {

    static final int MAX_LIMIT = 500;
    static final int MAX_WAIT_SECONDS = 25;

    private final Duration retention;
    private final int window;
    private final int padMillis;
    private final int pollMillis;
    private final int pullSubscriptions;
    private final int streamsPerSubscription;
    private final int streamsPerPrincipal;
    private final java.time.Duration sweepLookback;
    private final Duration beat;

    public FeedSettings(@Value("${suci.feed.retention-days:35}") int retentionDays, @Value("${suci.feed.window:5000}") int window,
            @Value("${suci.feed.pad-millis:50}") int padMillis, @Value("${suci.feed.poll-millis:250}") int pollMillis,
            @Value("${suci.feed.pull-subscriptions:20}") int pullSubscriptions,
            @Value("${suci.feed.streams-per-subscription:2}") int streamsPerSubscription, @Value("${suci.feed.streams-per-principal:8}") int streamsPerPrincipal,
            @Value("${suci.feed.sweep-lookback-seconds:900}") int sweepLookbackSeconds, @Value("${suci.feed.stream-beat-seconds:15}") int beatSeconds) {
        if (beatSeconds < 1 || beatSeconds > 120) {
            throw new IllegalArgumentException("suci.feed.stream-beat-seconds must be between 1 and 120: " + beatSeconds);
        }
        this.beat = Duration.ofSeconds(beatSeconds);
        if (retentionDays < 1 || retentionDays > 3650) {
            throw new IllegalArgumentException("suci.feed.retention-days must be between 1 and 3650: " + retentionDays);
        }
        if (window < 100 || window > 100_000) {
            throw new IllegalArgumentException("suci.feed.window must be between 100 and 100000: " + window);
        }
        if (padMillis < 1 || padMillis > 1_000) {
            throw new IllegalArgumentException("suci.feed.pad-millis must be between 1 and 1000: " + padMillis);
        }
        if (pollMillis < 20 || pollMillis > 5_000) {
            throw new IllegalArgumentException("suci.feed.poll-millis must be between 20 and 5000: " + pollMillis);
        }
        if (pullSubscriptions < 1 || pullSubscriptions > 1_000) {
            throw new IllegalArgumentException("suci.feed.pull-subscriptions must be between 1 and 1000: " + pullSubscriptions);
        }
        if (streamsPerSubscription < 1 || streamsPerSubscription > 100 || streamsPerPrincipal < 1 || streamsPerPrincipal > 1_000) {
            throw new IllegalArgumentException("suci.feed.streams-per-subscription must be 1 to 100 and suci.feed.streams-per-principal 1 to 1000");
        }
        if (sweepLookbackSeconds < 0 || sweepLookbackSeconds > 86_400) {
            throw new IllegalArgumentException("suci.feed.sweep-lookback-seconds must be between 0 and 86400: " + sweepLookbackSeconds);
        }
        this.streamsPerSubscription = streamsPerSubscription;
        this.streamsPerPrincipal = streamsPerPrincipal;
        this.sweepLookback = Duration.ofSeconds(sweepLookbackSeconds);
        this.retention = Duration.ofDays(retentionDays);
        this.window = window;
        this.padMillis = padMillis;
        this.pollMillis = pollMillis;
        this.pullSubscriptions = pullSubscriptions;
    }

    /** How long the log keeps its rows, and so how far back a cursor may replay. */
    public Duration retention() {
        return retention;
    }

    /** The positions one call scans, whatever it finds there: its work follows the log's volume, not what is hidden from the caller. */
    public int window() {
        return window;
    }

    /** A reply without a wait ends on a whole step of this many milliseconds from its start. */
    public int padMillis() {
        return padMillis;
    }

    /** How often a long poll looks again. */
    public int pollMillis() {
        return pollMillis;
    }

    /** A stream sends its cursor at this fixed beat, whatever happens: it keeps proxies open and its timing says nothing. */
    public Duration beat() {
        return beat;
    }

    /** Open streams (SSE) of one subscription, on this node. */
    public int streamsPerSubscription() {
        return streamsPerSubscription;
    }

    /** Open streams (SSE) of one principal, on this node. */
    public int streamsPerPrincipal() {
        return streamsPerPrincipal;
    }

    /**
     * How far behind its last progress each sweep looks again for window boundaries: a boundary whose Edition or window committed after the sweep
     * passed its time is still logged (it is never logged twice).
     */
    public Duration sweepLookback() {
        return sweepLookback;
    }

    /** Open pull subscriptions per principal; a new one closes their oldest. */
    public int pullSubscriptions() {
        return pullSubscriptions;
    }
}
