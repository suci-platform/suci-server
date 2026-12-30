// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.hosted;

/**
 * A provider's API key, held in memory only (it comes from {@code secrets.ini}, a {@code -file} twin or the environment, never from the
 * database). Its text is readable in this package alone, where {@link HostedHttp} puts it in the one header it belongs in; everywhere else,
 * including every {@code toString} of a record that holds it, it shows as a mask, so a log line, an audit record, a job's detail, a status
 * page or an error text cannot carry it by accident.
 */
public final class Secret {

    /** What a secret shows instead of itself. */
    public static final String MASK = "••••";

    private final String value;

    private Secret(String value) {
        this.value = value;
    }

    /** The secret, or null when nothing (or only blanks) is given. */
    public static Secret of(String value) {
        return value == null || value.isBlank() ? null : new Secret(value.strip());
    }

    /** The text itself: for {@link HostedHttp}'s header only. */
    String reveal() {
        return value;
    }

    @Override
    public String toString() {
        return MASK;
    }
}
