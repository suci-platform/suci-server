// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.embed.Embedder;
import com.ash.suci.persistence.PgVectors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The vector of a query, from the same model as the passages', but with little patience: a reader is waiting, and words alone still answer.
 * After a failure it is not asked again for a while (10 s, or the provider's Retry-After up to 60 s), so an outage does not slow every search.
 *
 * <p>S15: the embedder is the one {@link EmbedderRegistry#forQueries} gives for the model in use, whatever its kind: in mode {@code in-server}
 * the embedder's own query threads, which passages never take; in mode {@code worker} a client of its own; for a hosted model the endpoint's
 * query client, one attempt within 2.5 s, and the fifth of every cap kept for queries. When the model in use is hosted, the query's text is sent to
 * that endpoint (owner, 2026-12-29); a caller keeps it inside with {@code meaning=false}, which never reaches here. No vector is cached between
 * readers (design §6).
 */
public final class QueryVectors implements AutoCloseable {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(QueryVectors.class);
    static final Duration PATIENCE = Duration.ofSeconds(3);
    private static final Duration PAUSE = Duration.ofSeconds(10);
    private static final Duration MOST_PAUSE = Duration.ofSeconds(60);

    private final EmbedderRegistry embedders;
    private final boolean owned;
    /** Until when ({@code nanoTime}) no query is sent after a failure, or null; written whole, and a race only means one more try. */
    private volatile Long pausedUntil;

    /** @param embedders the node's embedders (not closed here) */
    public QueryVectors(EmbedderRegistry embedders) {
        this(embedders, false);
    }

    /** One embedder for every model (tests, the bench): closed with this when {@code owned}. */
    QueryVectors(Embedder embedder, boolean owned) {
        this(embedder == null ? null : new EmbedderRegistry() {
            @Override
            public Embedder forModel(PgVectors.Model model) {
                return embedder;
            }

            @Override
            public boolean on() {
                return embedder.usable();
            }

            @Override
            public void close() {
                embedder.close();
            }
        }, owned);
    }

    private QueryVectors(EmbedderRegistry embedders, boolean owned) {
        this.embedders = embedders;
        this.owned = owned;
    }

    /** Whether this node can embed a query at all. */
    public boolean on() {
        return embedders != null && embedders.on();
    }

    /**
     * Whether a query embedded for {@code model} leaves this host (S15 ruling 2; Fable's review B4): its embedder's {@link Embedder.Info#leavesHost}
     * (a hosted endpoint off this host, and a worker on another host too: the contract's literal rule), or an embedder declared other than
     * {@code local}; failing closed, true when this node has no embedder for the model. Nothing is sent to find out.
     */
    public boolean leavesHost(PgVectors.Model model) {
        if (model == null) {
            return false;
        }
        if (embedders == null) {
            return true;
        }
        try {
            Embedder.Info i = embedders.forQueries(model).info();
            return i.leavesHost() || !com.ash.suci.hosted.Residencies.LOCAL.equals(i.residency());
        } catch (Embedder.Unavailable e) {
            return true;
        }
    }

    /** Where a query for {@code model} goes (its path and residency, for the audit line); empty when this node cannot embed one. */
    public Optional<Embedder.Info> info(PgVectors.Model model) {
        if (embedders == null || model == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(embedders.forQueries(model).info());
        } catch (Embedder.Unavailable e) {
            return Optional.empty();
        }
    }

    /** The query's vector as PostgreSQL reads it, or none when the embedder does not give one. */
    public Optional<String> of(String query, PgVectors.Model model) {
        Long until = pausedUntil;
        if (embedders == null || until != null && System.nanoTime() - until < 0) {
            return Optional.empty();
        }
        try {
            Embedder embedder = embedders.forQueries(model);
            var answer = embedder.embed(List.of(new Embedder.Text("q", query)), Embedder.Kind.QUERY, new Embedder.Pin(model.id(), model.sha256(),
                    model.dimensions()));
            pausedUntil = null;
            float[] v = answer.vectors().getFirst();
            List<Float> values = new ArrayList<>(v.length);
            for (float x : v) {
                values.add(x);
            }
            return Optional.of(values.toString());
        } catch (Embedder.Unavailable e) {
            if (!Duration.ZERO.equals(e.retryAfter())) {     // zero: not yet checked at start, asked again on the next query (review L11)
                pause(e.retryAfter());
            }
            LOG.warn("Search: the embedder gave no vector for a query, so words alone are searched: {}", e.getMessage());
            return Optional.empty();
        } catch (Embedder.Refused e) {
            pause(null);
            LOG.warn("Search: the embedder gave no vector for a query, so words alone are searched: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private void pause(Duration asked) {
        Duration d = asked == null || asked.compareTo(PAUSE) < 0 ? PAUSE : asked.compareTo(MOST_PAUSE) > 0 ? MOST_PAUSE : asked;
        pausedUntil = System.nanoTime() + d.toNanos();
    }

    @Override
    public void close() {
        if (embedders != null && owned) {
            embedders.close();
        }
    }
}
