// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import com.ash.suci.hosted.Residencies;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * What turns texts into vectors for search: one abstraction for every embedding model, chosen by configuration (S11; S15, owner 2026-12-29).
 * The model inside the server ({@link OnnxEmbedder}), the ML worker over gRPC, or a hosted model over HTTP: callers ask through this seam and
 * never branch on which kind answers, and a new kind is a new implementation, never a change to callers. Every call names the model it wants
 * ({@link Pin}); an answer that is not one unit vector of the pinned size per text is refused.
 */
public interface Embedder extends AutoCloseable {

    enum Kind { QUERY, PASSAGE }

    /** One text to embed. {@code id} is the caller's position in the batch; an implementation that sends texts off the host never sends it. */
    record Text(String id, String text) {
    }

    /**
     * The model a call is for (S15): its id in {@code embed_models}, the SHA-256 that pins it (the model file's, or for a hosted model the
     * identity's), and its size. An implementation that runs another model refuses rather than answer.
     */
    record Pin(String modelId, String sha256, int dimensions) {
        public Pin {
            if (modelId == null || modelId.isBlank()) {
                throw new IllegalArgumentException("A pin names its model.");
            }
            if (sha256 == null || !sha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("A pin's hash is a lower-case SHA-256.");
            }
            if (dimensions < 1) {
                throw new IllegalArgumentException("A pin's size is at least one dimension.");
            }
        }
    }

    /**
     * How this embedder is reached (S15), for status, audit and the rules on what may leave.
     *
     * @param path       {@code in-server}, {@code worker} or {@code hosted}
     * @param residency  how far a text travels when sent to it ({@link Residencies}): what may be sent is decided by this, never by
     *                   {@code leavesHost}
     * @param maxBatch   the most texts one call may carry (the caller sends at most this many; an implementation may split further)
     * @param leavesHost whether a text crosses to another host on its way (a worker or a hosted endpoint that is not on a loopback address)
     */
    record Info(String path, String residency, int maxBatch, boolean leavesHost) {
        public Info {
            Objects.requireNonNull(path, "path");
            residency = Residencies.of(residency);
            if (maxBatch < 1) {
                throw new IllegalArgumentException("An embedder takes at least one text a call.");
            }
        }
    }

    /**
     * What the vectors depend on besides the model (S15: one shape for every kind).
     *
     * @param path    as {@link Info#path()}
     * @param sha256  the hash of the model that answered: the file's or the identity's
     * @param runtime what else the vectors depend on, by name: for a model file the runtime and the CPU ({@code tokenizerSha256},
     *                {@code onnxruntime}, {@code graphOptimization}, {@code intraOpThreads}, {@code pooling}, {@code cpuIsa}); for a hosted model
     *                {@code protocol}, {@code endpointHost} and {@code revision}. Never a key, a header or a text.
     */
    record Facts(String path, String sha256, Map<String, String> runtime) {
        public Facts {
            Objects.requireNonNull(path, "path");
            runtime = Collections.unmodifiableMap(new TreeMap<>(runtime));
        }

        /** {@link #sha256()} by its S11 name. */
        public String modelSha256() {
            return sha256;
        }
    }

    /**
     * One answer: a unit vector per text, in order.
     *
     * @param truncated how many texts were cut to fit the model
     * @param tokens    the provider's count of tokens, 0 when it gives none (a model in this installation gives none)
     */
    record Answer(List<float[]> vectors, int truncated, long tokens, Facts facts) {
        public Answer {
            vectors = List.copyOf(vectors);
            if (truncated < 0 || tokens < 0) {
                throw new IllegalArgumentException("An answer's counts are not negative.");
            }
            Objects.requireNonNull(facts, "facts");
        }
    }

    /**
     * No vector now: try later (the model is loading or failed to load, the worker is down, every permit is taken, the provider is busy or
     * refused the key). {@link #retryAfter()} is how long the provider asked to be left alone, when it said.
     */
    final class Unavailable extends RuntimeException {
        private final Duration retryAfter;

        public Unavailable(String message) {
            this(message, (Duration) null, null);
        }

        public Unavailable(String message, Throwable cause) {
            this(message, null, cause);
        }

        public Unavailable(String message, Duration retryAfter) {
            this(message, retryAfter, null);
        }

        public Unavailable(String message, Duration retryAfter, Throwable cause) {
            super(message, cause);
            this.retryAfter = retryAfter;
        }

        /** How long to wait before the next try, as the provider asked; null when it did not say. */
        public Duration retryAfter() {
            return retryAfter;
        }
    }

    /** An answer that must never be stored (another model, a wrong count or size, not of length one, a text the provider will not take). */
    final class Refused extends RuntimeException {
        public Refused(String message) {
            super(message);
        }
    }

    /** One unit vector per text, in order, from exactly the pinned model; Unavailable (try later) or Refused (never store). */
    Answer embed(List<Text> texts, Kind kind, Pin pin);

    /** How this embedder is reached. */
    Info info();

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
