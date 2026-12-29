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

    public FeedSettings(@Value("${suci.feed.retention-days:35}") int retentionDays, @Value("${suci.feed.window:5000}") int window,
            @Value("${suci.feed.pad-millis:50}") int padMillis, @Value("${suci.feed.poll-millis:250}") int pollMillis,
            @Value("${suci.feed.pull-subscriptions:20}") int pullSubscriptions) {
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

    /** Open pull subscriptions per principal; a new one closes their oldest. */
    public int pullSubscriptions() {
        return pullSubscriptions;
    }
}
