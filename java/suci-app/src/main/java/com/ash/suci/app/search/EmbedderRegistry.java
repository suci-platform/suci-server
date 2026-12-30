// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.embed.Embedder;
import com.ash.suci.persistence.PgVectors;

/**
 * One embedder per model this node needs (S15): the model in use and, during a switch, the model being moved to. {@link EmbedJob} and
 * {@link QueryVectors} ask here and never know which kind answers: a file model runs in this server or on the worker
 * ({@code suci.search.embed.mode}), a hosted model at the endpoint {@code suci.search.embed.hosted.*} names. Which one is configuration
 * only; no caller branches on {@link PgVectors.Model#kind()}.
 *
 * <p>S15 foundation: the signature. The {@code s15-embedder} lane builds it and its bean.
 */
public interface EmbedderRegistry extends AutoCloseable {

    /**
     * The embedder for {@code model}, built once and kept for the node's life. A model this node cannot reach (a hosted model and no endpoint
     * named, mode {@code off}) is {@link Embedder.Unavailable} with one sentence; nothing is sent anywhere to find that out.
     */
    Embedder forModel(PgVectors.Model model);

    /** Closes every embedder it built. */
    @Override
    void close();
}
