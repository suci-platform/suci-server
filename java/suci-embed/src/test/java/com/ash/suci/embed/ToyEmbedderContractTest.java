// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * {@link EmbedderContract} against the smallest embedder that keeps it: a vector from a hash of the text, scaled to length one, under one pinned
 * model of 128 dimensions. It proves the kit, and shows a new kind what "keeping the seam" means.
 */
class ToyEmbedderContractTest extends EmbedderContract {

    static final Embedder.Pin PIN = new Embedder.Pin("toy-128", "7".repeat(64), 128);

    /** A model of this installation, run here: residency local, nothing leaves. */
    static final class Toy implements Embedder {
        @Override
        public Answer embed(List<Text> texts, Kind kind, Pin pin) {
            if (!pin.sha256().equals(PIN.sha256())) {
                throw new Refused("the toy embedder runs a model that is not the pinned one");
            }
            if (pin.dimensions() != PIN.dimensions()) {
                throw new Refused("the toy model gives " + PIN.dimensions() + " dimensions, not " + pin.dimensions());
            }
            List<float[]> out = new ArrayList<>(texts.size());
            for (Text t : texts) {
                SplittableRandom r = new SplittableRandom(java.util.Arrays.hashCode((kind + t.text()).getBytes(StandardCharsets.UTF_8)));
                double[] v = new double[PIN.dimensions()];
                double square = 0;
                for (int d = 0; d < v.length; d++) {
                    v[d] = r.nextDouble(-1, 1);
                    square += v[d] * v[d];
                }
                float[] f = new float[v.length];
                for (int d = 0; d < v.length; d++) {
                    f[d] = (float) (v[d] / Math.sqrt(square));
                }
                out.add(f);
            }
            Embedder.check(out, texts.size(), pin.dimensions(), "the toy embedder");
            return new Answer(out, 0, 0, new Facts(info().path(), PIN.sha256(), Map.of("pooling", "toy/1")));
        }

        @Override
        public Info info() {
            return new Info("in-server", "local", 32, false);
        }

        @Override
        public void close() {
        }
    }

    @Override
    protected Embedder embedder() {
        return new Toy();
    }

    @Override
    protected Embedder.Pin pin() {
        return PIN;
    }
}
