// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed.hosted;

import com.ash.suci.embed.Embedder;
import com.ash.suci.hosted.HostedException;
import com.ash.suci.hosted.HostedHttp;
import com.ash.suci.hosted.HostedSettings;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A hosted embedding model behind the {@link Embedder} seam (S15 §1): OpenAI-compatible {@code POST /v1/embeddings}, which covers OpenAI, Azure
 * OpenAI, most bank gateways and local model servers. Every request goes through {@link HostedHttp}.
 *
 * <p><b>What is sent:</b> {@code {model, input, encoding_format: "float", dimensions?}} and nothing else: never the {@code user} field, a chunk
 * id, a path or a principal. A text's id is its position in the batch and is never sent either.
 *
 * <p><b>What is kept:</b> Sūci scales each vector to length one and rounds it to 16-bit floats; a zero vector, a wrong count, a wrong size or a
 * number that is not finite is {@link Embedder.Refused}. A text longer than the identity's {@code maxInputChars} is cut and counted in
 * {@code truncated}; a provider's "too long" is Refused, never retried with less text.
 *
 * <p><b>Failure</b> (design §4): a query has one attempt within {@link #QUERY_DEADLINE}; passages have {@code attempts} with a doubling, jittered
 * back-off to 30 s, and {@code Retry-After} is honoured to 60 s. 429 and 5xx: {@link Embedder.Unavailable} with the provider's wait. 401 and 403:
 * Unavailable, reported once, and nothing is sent for five minutes. Five passage calls failing in a row stop passage calls for 30 s, doubling to
 * ten minutes. {@link RateGate} keeps a fifth of every cap for queries.
 *
 * <p><b>Canary:</b> {@link #verify()} embeds {@link Canary#SENTENCES} and compares them with the stored canary; under {@link Canary#LEAST} the
 * embedder is unusable until the next start. Passages are checked at most 24 hours after the last check; queries are answered only once one
 * check has passed.
 *
 * <p>Thread-safe. Settings, identity and clients are final. The canary's and the key's state are volatile fields each written as a whole (a
 * race only means one more check or one more refusal); the circuit's counters change together and are guarded by their lock; {@link RateGate}
 * guards its own.
 */
public final class OpenAiEmbedder implements Embedder {

    public static final String PATH = "hosted";
    public static final String DEFAULT_PATH = "/v1/embeddings";
    /** A query's whole deadline (design §4: 2 s to connect, 2.5 s in all, inside the 3 s a reader waits). */
    public static final Duration QUERY_DEADLINE = Duration.ofMillis(2_500);
    public static final Duration QUERY_CONNECT = Duration.ofSeconds(2);
    public static final Duration PASSAGE_CONNECT = Duration.ofSeconds(10);
    static final Duration MOST_RETRY_AFTER = Duration.ofSeconds(60);
    static final Duration MOST_BACKOFF = Duration.ofSeconds(30);
    static final Duration KEY_PAUSE = Duration.ofMinutes(5);
    static final Duration CANARY_EVERY = Duration.ofHours(24);
    static final int CIRCUIT_FAILURES = 5;
    static final Duration CIRCUIT_FIRST = Duration.ofSeconds(30);
    static final Duration CIRCUIT_MOST = Duration.ofMinutes(10);

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * How passages are sent.
     *
     * @param maxBatch   the most texts in one request (1–256)
     * @param batchChars the most characters in one request (a single longer text goes alone)
     * @param attempts   tries for each passage request (1–10)
     * @param backoff    the first pause between tries, doubling with jitter to 30 s
     * @param deadline   one passage request's whole deadline
     */
    public record Settings(int maxBatch, int batchChars, int attempts, Duration backoff, Duration deadline, RateGate.Caps caps) {
        public Settings {
            if (maxBatch < 1 || maxBatch > 256 || batchChars < 1 || attempts < 1 || attempts > 10) {
                throw new IllegalArgumentException("A hosted embedder sends 1 to 256 texts a request, in 1 to 10 attempts.");
            }
            Objects.requireNonNull(backoff, "backoff");
            Objects.requireNonNull(deadline, "deadline");
            Objects.requireNonNull(caps, "caps");
        }
    }

    /**
     * What the node is told (status, audit, usage). Called on the embedding thread; an implementation does no slow work and throws nothing.
     * Sentences never carry a key, a text or a provider's body.
     */
    public interface Events {
        /** A request, or the requests of one call, that gave vectors or failed: counts only. */
        default void used(Kind kind, int requests, int texts, long tokens, int failures) {
        }

        /** The key was refused: reported once per refusal, not once per call. */
        default void unauthorized(String sentence) {
        }

        /** A passage call failed after its last attempt (busy, unreachable, refused). */
        default void failed(String sentence) {
        }

        /** The canary passed. */
        default void verified(double least) {
        }

        /** The canary moved: the embedder stops. */
        default void drifted(double least, String sentence) {
        }
    }

    /** How a pause is taken: the thread sleeps (tests record instead). */
    public interface Sleeper {
        void sleep(Duration d) throws InterruptedException;
    }

    private record Prepared(List<String> inputs, int truncated) {
    }

    private record Reply(List<float[]> vectors, long tokens) {
    }

    private final HostedHttp queries;
    private final HostedHttp passages;
    private final HostedIdentity identity;
    private final List<float[]> canary;
    private final Settings settings;
    private final Events events;
    private final InstantSource clock;
    private final Sleeper sleeper;
    private final RateGate gate;
    private final Info info;
    private final Facts facts;

    /** When the canary last passed, or null: written whole. */
    private volatile Instant verifiedAt;
    /** The sentence the canary stopped the embedder with, or null: once set, never cleared (the next start checks again). */
    private volatile String drift;
    /** Until when nothing is sent because the key was refused, or null. */
    private volatile Instant keyRefusedUntil;
    /** Whether a daily check started by a query is running (one at a time). */
    private final AtomicBoolean checking = new AtomicBoolean();

    private final Object circuitLock = new Object();
    // guarded by circuitLock
    private int failuresInRow;
    private Instant circuitOpenUntil;
    private Duration circuitNext = CIRCUIT_FIRST;

    OpenAiEmbedder(HostedHttp queries, HostedHttp passages, HostedIdentity identity, List<float[]> canary, Settings settings, Events events,
            InstantSource clock, Sleeper sleeper) {
        this.queries = Objects.requireNonNull(queries, "queries");
        this.passages = Objects.requireNonNull(passages, "passages");
        this.identity = Objects.requireNonNull(identity, "identity");
        this.canary = List.copyOf(canary);
        this.settings = Objects.requireNonNull(settings, "settings");
        this.events = events == null ? new Events() {
        } : events;
        this.clock = clock;
        this.sleeper = sleeper;
        this.gate = new RateGate(settings.caps(), clock);
        HostedSettings hs = passages.settings();
        this.info = new Info(PATH, hs.residency(), settings.maxBatch(), hs.leavesHost());
        this.facts = new Facts(PATH, identity.sha256(), Map.of("protocol", identity.protocol(), "endpointHost", hs.host(), "revision",
                identity.revision()));
        if (this.canary.size() != Canary.SENTENCES.size()) {
            throw new IllegalArgumentException("A hosted model's canary is eight vectors.");
        }
    }

    /**
     * Opens the embedder for one hosted model at one endpoint: two clients (the query path's connects within 2 s). Nothing is sent: the first
     * canary is {@link #verify()}'s, which the caller runs off the start's thread.
     *
     * @throws HostedException {@code CONFIG} when the TLS files cannot be used or plain http does not resolve to this host
     */
    public static OpenAiEmbedder open(HostedSettings endpoint, HostedIdentity identity, List<float[]> canary, Settings settings, Events events)
            throws HostedException {
        HostedHttp q = HostedHttp.open(endpoint, QUERY_CONNECT);
        try {
            HostedHttp p = HostedHttp.open(endpoint, PASSAGE_CONNECT);
            return new OpenAiEmbedder(q, p, identity, canary, settings, events, InstantSource.system(), Thread::sleep);
        } catch (HostedException | RuntimeException e) {
            q.close();
            throw e;
        }
    }

    /**
     * The canary a {@code search.model.add} proposal stores: the model's vectors of {@link Canary#SENTENCES}, embedded as passages, scaled and
     * rounded as every stored vector is. Sends the eight public sentences and nothing else.
     *
     * @throws HostedException      when the endpoint cannot be opened
     * @throws Embedder.Unavailable when it gives no answer; {@link Embedder.Refused} when the answer is not the model's
     */
    public static List<float[]> takeCanary(HostedSettings endpoint, HostedIdentity identity, Settings settings) throws HostedException {
        List<float[]> none = java.util.Collections.nCopies(Canary.SENTENCES.size(), new float[identity.dimensions()]);
        try (OpenAiEmbedder e = open(endpoint, identity, none, settings, null)) {
            Reply r = e.send(Kind.PASSAGE, e.prepare(Canary.SENTENCES, identity.prefix(false)).inputs());
            Embedder.check(r.vectors(), Canary.SENTENCES.size(), identity.dimensions(), "the hosted embedder at " + e.host());
            return List.copyOf(r.vectors());
        }
    }

    @Override
    public Info info() {
        return info;
    }

    public HostedIdentity identity() {
        return identity;
    }

    /** The endpoint's host, for audit and status. */
    public String host() {
        return passages.host();
    }

    @Override
    public boolean usable() {
        return drift == null;
    }

    /** Why it stopped (the canary moved, or the key is refused now), or null. */
    public String problem() {
        String d = drift;
        if (d != null) {
            return d;
        }
        Instant k = keyRefusedUntil;
        return k != null && clock.instant().isBefore(k) ? "The hosted endpoint at " + host() + " refused the key." : null;
    }

    @Override
    public Answer embed(List<Text> texts, Kind kind, Pin pin) {
        if (!identity.sha256().equals(pin.sha256()) || identity.dimensions() != pin.dimensions()) {
            throw new Refused("the hosted embedder runs the model " + identity.sha256().substring(0, 12) + ", not the one asked for");
        }
        ready(kind);
        if (texts.isEmpty()) {
            return new Answer(List.of(), 0, 0, facts);
        }
        boolean query = kind == Kind.QUERY;
        List<String> all = new ArrayList<>(texts.size());
        texts.forEach(t -> all.add(t.text()));
        Prepared p = prepare(all, identity.prefix(query));
        Reply r = send(kind, p.inputs());
        Embedder.check(r.vectors(), texts.size(), identity.dimensions(), "the hosted embedder at " + host());
        return new Answer(r.vectors(), p.truncated(), r.tokens(), facts);
    }

    /** The inputs in requests of at most {@code maxBatch} texts and {@code batchChars} characters (a longer single text goes alone). */
    private Reply send(Kind kind, List<String> inputs) {
        List<float[]> vectors = new ArrayList<>(inputs.size());
        long tokens = 0;
        int from = 0;
        while (from < inputs.size()) {
            int to = from, chars = 0;
            while (to < inputs.size() && to - from < settings.maxBatch() && (to == from || chars + inputs.get(to).length() <= settings.batchChars())) {
                chars += inputs.get(to).length();
                to++;
            }
            Reply r = request(kind, inputs.subList(from, to), chars);
            vectors.addAll(r.vectors());
            tokens += r.tokens();
            from = to;
        }
        return new Reply(vectors, tokens);
    }

    /**
     * Embeds the canary's sentences and compares them with the stored canary. Called at start (off the start's thread), every 24 hours by the
     * passage path, and before each re-embed.
     *
     * @return the least cosine
     * @throws Embedder.Unavailable when the endpoint gave no answer (nothing is decided), or the canary moved (the embedder stops)
     */
    public double verify() {
        String d = drift;
        if (d != null) {
            throw new Unavailable(d);
        }
        Reply r = send(Kind.PASSAGE, prepare(Canary.SENTENCES, identity.prefix(false)).inputs());
        double least = Canary.least(canary, r.vectors());
        if (!(least >= Canary.LEAST)) {
            String sentence = "The hosted model at " + host() + " no longer gives its canary's vectors (least cosine " + String.format(java.util.Locale.ROOT,
                    "%.4f", least) + ", under " + Canary.LEAST + "), so it embeds nothing until the next start.";
            drift = sentence;
            events.drifted(least, sentence);
            throw new Unavailable(sentence);
        }
        verifiedAt = clock.instant();
        events.verified(least);
        return least;
    }

    @Override
    public void close() {
        queries.close();
        passages.close();
    }

    /** Refuses before anything is sent: a moved canary, a refused key, an unchecked model, an open circuit. */
    private void ready(Kind kind) {
        String d = drift;
        if (d != null) {
            throw new Unavailable(d);
        }
        Instant now = clock.instant();
        Instant k = keyRefusedUntil;
        if (k != null && now.isBefore(k)) {
            throw new Unavailable("The hosted endpoint at " + host() + " refused the key; it is asked again after a pause.", Duration.between(now, k));
        }
        if (kind == Kind.QUERY) {
            Instant v = verifiedAt;
            if (v == null) {
                // a zero wait (S15 leakage v9 review L11): the check runs at start on a thread of its own, so the next query may find it done;
                // a caller does not pause meaning for this
                throw new Unavailable("The hosted model at " + host() + " has not yet been checked against its canary.", Duration.ZERO);
            }
            if (!now.isBefore(v.plus(CANARY_EVERY)) && checking.compareAndSet(false, true)) {
                // a reader does not wait for the daily check: it runs beside the query, once
                Thread.ofVirtual().name("embed-canary").start(() -> {
                    try {
                        verify();
                    } catch (RuntimeException e) {
                        // the events said it; the passage path checks again
                    } finally {
                        checking.set(false);
                    }
                });
            }
            return;
        }
        synchronized (circuitLock) {
            if (circuitOpenUntil != null && now.isBefore(circuitOpenUntil)) {
                throw new Unavailable("Passage requests to the hosted endpoint at " + host() + " are paused after repeated failures.", Duration.between(now,
                        circuitOpenUntil));
            }
        }
        Instant v = verifiedAt;
        if (v == null || !now.isBefore(v.plus(CANARY_EVERY))) {
            verify();
        }
    }

    /** The prefix, then the cut to {@code maxInputChars} (never inside a surrogate pair). */
    private Prepared prepare(List<String> texts, String prefix) {
        int most = identity.maxInputChars(), truncated = 0;
        List<String> out = new ArrayList<>(texts.size());
        for (String t : texts) {
            String s = prefix + t;
            if (s.length() > most) {
                int cut = Character.isHighSurrogate(s.charAt(most - 1)) ? most - 1 : most;
                s = s.substring(0, cut);
                truncated++;
            }
            out.add(s);
        }
        return new Prepared(out, truncated);
    }

    /** One request for at most a batch, with the rules of design §4. */
    private Reply request(Kind kind, List<String> inputs, int chars) {
        boolean query = kind == Kind.QUERY;
        long estimate = RateGate.estimate(chars, inputs.size());
        gate.take(kind, estimate);
        String body = body(inputs);
        int attempts = query ? 1 : settings.attempts();
        for (int attempt = 1;; attempt++) {
            HostedHttp.Response answer;
            try {
                answer = (query ? queries : passages).post(body, Map.of(), query ? QUERY_DEADLINE : settings.deadline());
            } catch (HostedException e) {
                switch (e.kind()) {
                    case UNAUTHORIZED -> {
                        events.used(kind, 1, inputs.size(), 0, 1);
                        Instant until = clock.instant().plus(KEY_PAUSE);
                        Instant before = keyRefusedUntil;
                        keyRefusedUntil = until;
                        if (before == null || !clock.instant().isBefore(before)) {
                            events.unauthorized(e.getMessage());
                        }
                        throw new Unavailable(e.getMessage(), KEY_PAUSE);
                    }
                    case REFUSED, CONFIG -> {
                        events.used(kind, 1, inputs.size(), 0, 1);
                        if (!query) {
                            events.failed(e.getMessage());
                        }
                        throw new Refused(refusal(e));
                    }
                    case UNAVAILABLE, TIMEOUT -> {
                        events.used(kind, 1, inputs.size(), 0, 1);
                        Duration asked = e.retryAfter() == null ? null : min(e.retryAfter(), MOST_RETRY_AFTER);
                        if (attempt >= attempts) {
                            if (!query) {
                                failure();
                                events.failed(e.getMessage());
                            }
                            throw new Unavailable(e.getMessage(), asked);
                        }
                        pause(asked != null ? asked : backoff(attempt));
                        continue;
                    }
                    default -> throw new IllegalStateException("every kind is handled above");
                }
            }
            Reply r = parse(answer.body(), inputs.size());
            gate.settle(estimate, r.tokens());
            events.used(kind, 1, inputs.size(), r.tokens(), 0);
            if (!query) {
                success();
            }
            return r;
        }
    }

    /** The request: model, input, encoding_format and (when the identity says so) dimensions; nothing else, ever. */
    private String body(List<String> inputs) {
        ObjectNode o = JSON.createObjectNode();
        o.put("model", identity.model());
        ArrayNode in = o.putArray("input");
        inputs.forEach(in::add);
        o.put("encoding_format", "float");
        if (identity.sendDimensions()) {
            o.put("dimensions", identity.dimensions());
        }
        try {
            return JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("an embeddings request could not be written", e);
        }
    }

    /** {@code {data: [{index, embedding}], usage: {total_tokens}}}, put in the order of the inputs, scaled to length one, rounded to fp16. */
    private Reply parse(String body, int count) {
        String who = "the hosted embedder at " + host();
        JsonNode n;
        try {
            n = JSON.readTree(body);
        } catch (JsonProcessingException e) {
            n = null;
        }
        JsonNode data = n == null ? null : n.get("data");
        if (data == null || !data.isArray()) {
            throw new Refused(who + " answered with something that is not an embeddings answer");
        }
        if (data.size() != count) {
            throw new Refused(who + " did not answer the passages it was asked for");
        }
        float[][] out = new float[count][];
        for (JsonNode item : data) {
            JsonNode ix = item.get("index"), emb = item.get("embedding");
            if (ix == null || !ix.canConvertToInt() || ix.intValue() < 0 || ix.intValue() >= count || out[ix.intValue()] != null || emb == null
                    || !emb.isArray()) {
                throw new Refused(who + " did not answer the passages it was asked for");
            }
            if (emb.size() != identity.dimensions()) {
                throw new Refused(who + " answered with vectors of " + emb.size() + " dimensions, not the model's " + identity.dimensions());
            }
            out[ix.intValue()] = unit(emb, who);
        }
        JsonNode usage = n.get("usage");
        long tokens = 0;
        if (usage != null) {
            JsonNode t = usage.has("total_tokens") ? usage.get("total_tokens") : usage.get("prompt_tokens");
            tokens = t != null && t.canConvertToLong() && t.longValue() > 0 ? t.longValue() : 0;
        }
        return new Reply(List.of(out), tokens);
    }

    /** Scaled to length one by Sūci (normalise: client), then each number rounded to a 16-bit float, as the in-server path stores it. */
    static float[] unit(JsonNode emb, String who) {
        double[] v = new double[emb.size()];
        double square = 0;
        for (int i = 0; i < v.length; i++) {
            JsonNode x = emb.get(i);
            if (x == null || !x.isNumber()) {
                throw new Refused(who + " answered with a vector that is not numbers");
            }
            v[i] = x.doubleValue();
            square += v[i] * v[i];
        }
        double norm = Math.sqrt(square);
        if (!(norm > 0) || Double.isInfinite(norm)) {
            throw new Refused(who + " answered with a zero vector or one that is not finite");
        }
        float[] out = new float[v.length];
        for (int i = 0; i < v.length; i++) {
            out[i] = Float.float16ToFloat(Float.floatToFloat16((float) (v[i] / norm)));
        }
        return out;
    }

    private String refusal(HostedException e) {
        int s = e.status();
        String why = s == 400 || s == 413 || s == 422 ? "; a text may be longer than the model takes" : "";
        String m = e.getMessage();
        return Character.toLowerCase(m.charAt(0)) + m.substring(1, m.length() - 1) + why;
    }

    private void pause(Duration d) {
        try {
            sleeper.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable("The request to the hosted endpoint at " + host() + " was interrupted.", e);
        }
    }

    /** 200 ms doubling, with up to a quarter of jitter, at most 30 s. */
    private Duration backoff(int attempt) {
        long base = settings.backoff().toMillis() << Math.min(attempt - 1, 20);
        long ms = Math.min(MOST_BACKOFF.toMillis(), base);
        return Duration.ofMillis(ms + ThreadLocalRandom.current().nextLong(ms / 4 + 1));
    }

    private void failure() {
        synchronized (circuitLock) {
            if (++failuresInRow >= CIRCUIT_FAILURES) {
                circuitOpenUntil = clock.instant().plus(circuitNext);
                circuitNext = min(circuitNext.multipliedBy(2), CIRCUIT_MOST);
                failuresInRow = 0;
            }
        }
    }

    private void success() {
        synchronized (circuitLock) {
            failuresInRow = 0;
            circuitOpenUntil = null;
            circuitNext = CIRCUIT_FIRST;
        }
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }
}
