// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.tier2.Tier2Settings;
import java.time.Duration;
import java.util.function.Function;

/**
 * The embedding worker's settings ({@code suci.search.embed.*}); off, and nothing is sent anywhere, while {@code endpoint} is empty. Which model
 * it must run is not a setting: the database says it ({@code embed_models}), with the hash of its file.
 */
public record EmbedSettings(String endpoint, int concurrency, Duration deadline, int attempts, Duration backoff, int batch) {

    public static final String PREFIX = "suci.search.embed.";
    /** Whether passages may go in plain text to a worker off this host. */
    public static final String ALLOW_PLAINTEXT_REMOTE = PREFIX + "allow-plaintext-remote";

    public static EmbedSettings from(Function<String, String> get) {
        String endpoint = get.apply(PREFIX + "endpoint");
        return new EmbedSettings(endpoint == null ? "" : endpoint.strip(), integer(get, "concurrency", 2, 64),
                Duration.ofSeconds(integer(get, "deadline-seconds", 60, 600)), integer(get, "attempts", 3, 10),
                Duration.ofMillis(integer(get, "backoff-millis", 200, 60_000)), integer(get, "batch", 32, 256));
    }

    public boolean on() {
        return !endpoint.isEmpty();
    }

    /** Whether passages would leave this host in plain text. */
    public boolean remote() {
        return on() && !Tier2Settings.loopback(endpoint);
    }

    private static int integer(Function<String, String> get, String key, int dflt, int most) {
        String v = get.apply(PREFIX + key);
        try {
            int n = v == null || v.isBlank() ? dflt : Integer.parseInt(v.strip());
            if (n >= 1 && n <= most) {
                return n;
            }
        } catch (NumberFormatException e) {
            // the same sentence below
        }
        throw new IllegalArgumentException(PREFIX + key + " must be a whole number from 1 to " + most + ": " + v);
    }
}
