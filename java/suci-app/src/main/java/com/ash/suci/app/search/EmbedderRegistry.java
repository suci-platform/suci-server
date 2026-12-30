// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.embed.Embedder;
import com.ash.suci.persistence.PgVectors;

/**
 * One embedder per model this node needs (S15): the model in use and, during a switch, the model being moved to. {@link EmbedJob} and
 * {@link QueryVectors} ask here and never know which kind answers: a file model runs in this server or on the worker
 * ({@code suci.search.embed.mode}), a hosted model at the endpoint {@code suci.search.embed.hosted.*} names. Which one is configuration
 * only; no caller branches on {@link PgVectors.Model#kind()}. The node's implementation is {@link NodeEmbedders}.
 */
public interface EmbedderRegistry extends AutoCloseable {

    /**
     * The embedder for {@code model}, built once and kept for the node's life. A model this node cannot reach (a hosted model and no endpoint
     * named, mode {@code off}) is {@link Embedder.Unavailable} with one sentence; nothing is sent anywhere to find that out.
     */
    Embedder forModel(PgVectors.Model model);

    /**
     * The embedder a reader's query goes to for {@code model}: the same model, on a path of its own where there is one (the worker's own client;
     * a hosted endpoint's query client and reserved share), so a backlog of passages never makes a reader wait.
     */
    default Embedder forQueries(PgVectors.Model model) {
        return forModel(model);
    }

    /** Whether this node can make any vector at all (a file model's embedder, or a hosted endpoint named). */
    default boolean on() {
        return true;
    }

    /**
     * Checks {@code model} now, before a re-embed (S15 §1): a hosted model embeds its canary again and stops if it moved; a file model is pinned
     * by its hash and needs no check.
     *
     * @throws Embedder.Unavailable when the model cannot be reached or its canary moved
     */
    default void check(PgVectors.Model model) {
        forModel(model);
    }

    /** The host a model's texts are sent to, for audit records; empty when they stay in this server or go to the worker. */
    default String endpointHost(PgVectors.Model model) {
        return "";
    }

    /** Closes every embedder it built. */
    @Override
    void close();
}
