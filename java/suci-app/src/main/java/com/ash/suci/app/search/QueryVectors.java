// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.tier2.EmbedClient;
import com.ash.suci.app.tier2.Tier2Client;
import com.ash.suci.ml.v1.EmbedKind;
import com.ash.suci.ml.v1.Passage;
import com.ash.suci.persistence.PgVectors;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * The vector of a query, from the same worker and model as the passages', but with little patience: a reader is waiting, and words alone still
 * answer. After a failure it is not asked again for a while, so an outage does not slow every search.
 */
public final class QueryVectors implements AutoCloseable {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(QueryVectors.class);
    private static final Duration PATIENCE = Duration.ofSeconds(3);
    private static final long PAUSE_NANOS = Duration.ofSeconds(10).toNanos();

    private final EmbedClient client;
    /** When a failure was last seen ({@code nanoTime}), or null; a race only means one more try. */
    private volatile Long failedAt;

    /** @param settings where the worker is; off: every query is answered by words alone */
    public QueryVectors(EmbedSettings settings) {
        this.client = settings.on() ? new EmbedClient(settings.endpoint(), 4, PATIENCE, 1, Duration.ofMillis(1)) : null;
    }

    public boolean on() {
        return client != null;
    }

    /** The query's vector as PostgreSQL reads it, or none when the worker does not give one. */
    public Optional<String> of(String query, PgVectors.Model model) {
        Long failed = failedAt;
        if (client == null || failed != null && System.nanoTime() - failed < PAUSE_NANOS) {
            return Optional.empty();
        }
        try {
            var answer = client.embed(List.of(Passage.newBuilder().setId("q").setText(query).build()), EmbedKind.QUERY, model.sha256(), model.dimensions());
            failedAt = null;
            return Optional.of(answer.getVectors(0).getValuesList().toString());
        } catch (Tier2Client.Unavailable | Tier2Client.Refused e) {
            failedAt = System.nanoTime();
            LOG.warn("Search: the embedding worker gave no vector for a query, so words alone are searched: {}", e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public void close() {
        if (client != null) {
            client.close();
        }
    }
}
