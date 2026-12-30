// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import com.ash.suci.embed.Embedder;
import java.util.List;
import java.util.function.Supplier;

/**
 * Embeds nothing under a model with no APPROVED card (in production), in this server or through the worker: the hash asked for is the one the
 * embedder verifies or refuses, so it is the hash of what runs. The hold travels as the cause of {@link Embedder.Unavailable}, so a query falls
 * back to words and a job waits.
 */
final class GatedEmbedder implements Embedder {

    private final Embedder delegate;
    private final Supplier<ModelGate> gate;

    GatedEmbedder(Embedder delegate, Supplier<ModelGate> gate) {
        this.delegate = delegate;
        this.gate = gate;
    }

    @Override
    public Answer embed(List<Text> texts, Kind kind, Pin pin) {
        try {
            gate.get().require("EMBED", pin.sha256(), "embedding model");
        } catch (ModelHeld h) {
            throw new Unavailable(h.getMessage(), h);
        }
        return delegate.embed(texts, kind, pin);
    }

    @Override
    public Info info() {
        return delegate.info();
    }

    @Override
    public boolean usable() {
        return delegate.usable();
    }

    @Override
    public void close() {
        delegate.close();
    }
}
