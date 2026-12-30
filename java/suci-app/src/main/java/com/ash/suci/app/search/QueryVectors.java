// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.tier2.EmbedClient;
import com.ash.suci.embed.Embedder;
import com.ash.suci.persistence.PgVectors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The vector of a query, from the same model as the passages', but with little patience: a reader is waiting, and words alone still answer.
 * After a failure it is not asked again for a while, so an outage does not slow every search. In mode {@code in-server} the query runs on the
 * embedder's own query threads, which passages never take; in mode {@code worker} on a client of its own.
 */
public final class QueryVectors implements AutoCloseable {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(QueryVectors.class);
    static final Duration PATIENCE = Duration.ofSeconds(3);
    private static final long PAUSE_NANOS = Duration.ofSeconds(10).toNanos();

    private final Embedder embedder;
    private final boolean owned;
    /** When a failure was last seen ({@code nanoTime}), or null; a race only means one more try. */
    private volatile Long failedAt;

    /** @param settings where the worker is; no worker: every query is answered by words alone */
    public QueryVectors(EmbedSettings settings) {
        this(settings.worker() ? new WorkerEmbedder(new EmbedClient(settings.endpoint(), 4, PATIENCE, 1, Duration.ofMillis(1)), settings.remote()) : null,
                true);
    }

    /** @param settings the mode; {@code inServer} is the node's in-server embedder (not closed here), used in mode {@code in-server} */
    public QueryVectors(EmbedSettings settings, Embedder inServer) {
        this(settings.inServer() ? inServer : settings.worker() ? new WorkerEmbedder(new EmbedClient(settings.endpoint(), 4, PATIENCE, 1, Duration.ofMillis(1)),
                settings.remote()) : null, !settings.inServer());
    }

    QueryVectors(Embedder embedder, boolean owned) {
        this.embedder = embedder;
        this.owned = owned;
    }

    public boolean on() {
        return embedder != null && embedder.usable();
    }

    /** The query's vector as PostgreSQL reads it, or none when the embedder does not give one. */
    public Optional<String> of(String query, PgVectors.Model model) {
        Long failed = failedAt;
        if (embedder == null || failed != null && System.nanoTime() - failed < PAUSE_NANOS) {
            return Optional.empty();
        }
        try {
            var answer = embedder.embed(List.of(new Embedder.Text("q", query)), Embedder.Kind.QUERY, new Embedder.Pin(model.id(), model.sha256(),
                    model.dimensions()));
            failedAt = null;
            float[] v = answer.vectors().getFirst();
            List<Float> values = new ArrayList<>(v.length);
            for (float x : v) {
                values.add(x);
            }
            return Optional.of(values.toString());
        } catch (Embedder.Unavailable | Embedder.Refused e) {
            failedAt = System.nanoTime();
            LOG.warn("Search: the embedder gave no vector for a query, so words alone are searched: {}", e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public void close() {
        if (embedder != null && owned) {
            embedder.close();
        }
    }
}
