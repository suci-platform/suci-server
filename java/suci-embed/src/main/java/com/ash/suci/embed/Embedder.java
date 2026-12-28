// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import java.util.List;

/**
 * What turns texts into vectors for search (S11): the model inside the server ({@link OnnxEmbedder}) or the ML worker over gRPC. Either way the
 * model is pinned by the SHA-256 of its {@code model.onnx}, and an answer that is not one unit vector of the right size per text is refused.
 */
public interface Embedder extends AutoCloseable {

    enum Kind { QUERY, PASSAGE }

    record Text(String id, String text) {
    }

    /** What the vectors depend on besides the model: they are the same only on the same runtime and kind of CPU. */
    record Facts(String path, String modelSha256, String tokenizerSha256, String onnxruntime, String graphOptimization, int intraOpThreads,
            String pooling, String cpuIsa) {
    }

    record Answer(List<float[]> vectors, int truncated, Facts facts) {
    }

    /** No vector now: try later (the model is loading or failed to load, the worker is down, every permit is taken). */
    final class Unavailable extends RuntimeException {
        public Unavailable(String message) {
            super(message);
        }

        public Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** An answer that must never be stored (another model, a wrong size, not of length one). */
    final class Refused extends RuntimeException {
        public Refused(String message) {
            super(message);
        }
    }

    /** One unit vector per text, in order, from exactly the pinned model; Unavailable (try later) or Refused (never store). */
    Answer embed(List<Text> texts, Kind kind, String modelSha256, int dimensions);

    /** Whether it may give vectors now or soon; false once it failed for good (the next start tries again). */
    default boolean usable() {
        return true;
    }

    @Override
    void close();

    /** The checks every implementation makes on an answer before it is returned: right count, right dimension, length one, no NaN. */
    static void check(List<float[]> vectors, int count, int dimensions, String who) {
        if (vectors.size() != count) {
            throw new Refused(who + " did not answer the passages it was asked for");
        }
        for (float[] v : vectors) {
            double square = 0;
            for (float x : v) {
                square += (double) x * x;
            }
            if (v.length != dimensions || !(Math.abs(square - 1) < 0.01)) {         // written so that NaN is refused too
                throw new Refused(who + " answered with a vector that is not of length one in " + dimensions + " dimensions");
            }
        }
    }
}
