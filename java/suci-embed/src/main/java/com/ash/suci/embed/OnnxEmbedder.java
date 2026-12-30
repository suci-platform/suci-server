// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtLoggingLevel;
import ai.onnxruntime.OrtSession;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * multilingual-e5-small inside the server (S11), with the worker's recipe exactly ({@code embed_engine.py}): the prefix {@code "query: "} or
 * {@code "passage: "}; at most 512 tokens; each text run on its own, never padded into a batch; attention mask all ones, token types all zeros;
 * {@code last_hidden_state} averaged over the tokens in 64-bit, scaled to unit length and rounded to 16-bit floats. The session options are the
 * worker's (one intra-op and one inter-op thread, sequential, EXTENDED optimisation, no memory pattern, deterministic compute); parallelism
 * comes from running texts side by side on {@link EmbedLanes}, one {@link OrtSession} for all ({@code run} is thread-safe).
 *
 * <p>{@link #start} loads in the background so that the server's start is not delayed: until then, and for good if loading fails, every call is
 * {@link Embedder.Unavailable}; the next start tries again.
 */
public final class OnnxEmbedder implements Embedder {

    public static final String PATH = "in-server";
    public static final String POOLING = "e5-mean-fp16/1";
    public static final String GRAPH_OPTIMIZATION = "ORT_ENABLE_EXTENDED";
    public static final int MAX_TOKENS = 512;
    /** The most texts one call takes: each runs on its own, so this only bounds a call's time (the embed job's largest batch). */
    public static final int MAX_BATCH = 256;
    private static final Info INFO = new Info(PATH, "local", MAX_BATCH, false);
    private static final String OUTPUT = "last_hidden_state";

    /**
     * Which model file to load: the model the database names and the SHA-256 of its {@code model.onnx} ({@code embed_models}). Not
     * {@link Embedder.Pin}, which each call names and which is checked against what was loaded.
     */
    public record Pin(String model, String sha256) {
    }

    /** Where the model is and how much CPU it may use on this node. */
    public record Settings(Path modelsDir, Path cacheDir, String nodeId, int queryThreads, int passageThreads, Duration queryPatience) {
    }

    /** Told once how loading ended: the facts of the loaded model, or the one sentence that says why it was not loaded. */
    public interface Outcome {
        void loaded(Facts facts, ModelFolder.Ready ready, long millis);

        void failed(String sentence, Throwable cause);
    }

    private record Loaded(OrtSession session, E5Tokenizer tokenizer, int dimensions, Facts facts) {
    }

    private final EmbedLanes lanes;
    private final Duration patience;
    /** Set once by the load, taken once by {@link #close}: whichever of the two sees the other closes the session, never both. */
    private final java.util.concurrent.atomic.AtomicReference<Loaded> loaded = new java.util.concurrent.atomic.AtomicReference<>();
    private volatile String failure;
    private volatile boolean closed;

    private OnnxEmbedder(EmbedLanes lanes, Duration patience) {
        this.lanes = lanes;
        this.patience = patience;
    }

    /** Starts loading on a background (platform) thread and returns at once. */
    public static OnnxEmbedder start(Settings s, Supplier<Pin> pin, Outcome outcome) {
        OnnxEmbedder e = new OnnxEmbedder(new EmbedLanes(s.queryThreads(), s.passageThreads()), s.queryPatience());
        Thread.ofPlatform().name("suci-embed-load").daemon(true).start(() -> e.load(s, pin, outcome));
        return e;
    }

    /** Loads now, on this thread (tests, tools): Unavailable with the sentence when the model cannot be loaded. */
    public static OnnxEmbedder open(Settings s, Pin pin) {
        OnnxEmbedder e = new OnnxEmbedder(new EmbedLanes(s.queryThreads(), s.passageThreads()), s.queryPatience());
        String[] why = new String[1];
        e.load(s, () -> pin, new Outcome() {
            @Override
            public void loaded(Facts facts, ModelFolder.Ready ready, long millis) {
            }

            @Override
            public void failed(String sentence, Throwable cause) {
                why[0] = sentence;
            }
        });
        if (why[0] != null) {
            e.close();
            throw new Unavailable(why[0]);
        }
        return e;
    }

    /** The sentence for a model that was not loaded. */
    public static String sentence(String model, String reason) {
        return "The embedding model " + (model == null || model.isBlank() ? "" : model + " ") + "was not loaded: " + reason + ".";
    }

    private void load(Settings s, Supplier<Pin> pins, Outcome outcome) {
        long t0 = System.nanoTime();
        Pin pin = null;
        try {
            pin = pins.get();
            ModelFolder.Ready ready = ModelFolder.prepare(s.modelsDir(), pin.model(), pin.sha256(), s.cacheDir(), s.nodeId());
            int dims = new ObjectMapper().readTree(Files.readAllBytes(ready.config())).path("hidden_size").asInt();
            E5Tokenizer tok = E5Tokenizer.load(ready.tokenizer(), MAX_TOKENS);
            OrtEnvironment env = environment();
            OrtSession session;
            try (OrtSession.SessionOptions o = new OrtSession.SessionOptions()) {
                o.setIntraOpNumThreads(1);
                o.setInterOpNumThreads(1);
                o.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL);
                o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.EXTENDED_OPT);
                o.setMemoryPatternOptimization(false);
                o.setDeterministicCompute(true);
                // loaded from the joined file's path, hashed just before by ModelFolder, never from a byte[] on the Java heap
                session = env.createSession(ready.model().toString(), o);
            }
            if (!session.getInputNames().containsAll(Set.of("input_ids", "attention_mask", "token_type_ids")) || !session.getOutputNames().contains(OUTPUT)) {
                session.close();
                throw new ModelPieces.Failure("the model does not have the inputs and output of multilingual-e5-small");
            }
            Facts facts = facts(pin.sha256(), ready.tokenizerSha256(), env.getVersion(), cpuIsa());
            if (closed) {
                session.close();
                return;
            }
            Loaded mine = new Loaded(session, tok, dims, facts);
            loaded.set(mine);
            // close() may have run between the check above and the set: it found nothing to close, so the load closes what it made, once
            // the lanes have ended (a call may have picked the model up in between)
            if (closed && loaded.compareAndSet(mine, null)) {
                closeAfter(lanes, CLOSE_WAIT, session);
                return;
            }
            outcome.loaded(facts, ready, (System.nanoTime() - t0) / 1_000_000);
        } catch (ModelPieces.Failure e) {
            fail(outcome, pin, e.getMessage(), e);
        } catch (OrtException e) {
            fail(outcome, pin, "ONNX Runtime did not load the model (" + e.getCode() + ")", e);
        } catch (IOException e) {
            fail(outcome, pin, "a file of the model cannot be read (" + e.getClass().getSimpleName() + ")", e);
        } catch (UnsatisfiedLinkError | ExceptionInInitializerError | NoClassDefFoundError e) {
            fail(outcome, pin, "the native library of ONNX Runtime does not load on this system", e);
        } catch (RuntimeException e) {
            fail(outcome, pin, "loading stopped (" + e.getClass().getSimpleName() + ")", e);
        }
    }

    /** What the vectors depend on besides the model file: the tokenizer, the runtime, the session options, the pooling and the CPU. */
    static Facts facts(String modelSha256, String tokenizerSha256, String onnxruntime, String cpuIsa) {
        Map<String, String> runtime = new TreeMap<>();
        runtime.put("tokenizerSha256", tokenizerSha256);
        runtime.put("onnxruntime", onnxruntime);
        runtime.put("graphOptimization", GRAPH_OPTIMIZATION);
        runtime.put("intraOpThreads", "1");
        runtime.put("pooling", POOLING);
        runtime.put("cpuIsa", cpuIsa);
        return new Facts(PATH, modelSha256, runtime);
    }

    private static OrtEnvironment environment() {
        return OrtEnvironment.getEnvironment(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR, "suci-embed");
    }

    private void fail(Outcome outcome, Pin pin, String reason, Throwable cause) {
        failure = sentence(pin == null ? null : pin.model(), reason.replaceAll("[.\\s]+$", ""));
        outcome.failed(failure, cause);
    }

    /** Null while loading or when loaded; the sentence once loading failed. */
    public String failure() {
        return failure;
    }

    public boolean ready() {
        return loaded.get() != null;
    }

    public EmbedLanes lanes() {
        return lanes;
    }

    @Override
    public boolean usable() {
        return failure == null && !closed;
    }

    @Override
    public Info info() {
        return INFO;
    }

    @Override
    public Answer embed(List<Text> texts, Kind kind, Embedder.Pin pin) {
        return embed(texts, kind, pin.sha256(), pin.dimensions());
    }

    /** {@link #embed(List, Kind, Embedder.Pin)} by the file's hash and size alone, for tools and the parity test. */
    public Answer embed(List<Text> texts, Kind kind, String modelSha256, int dimensions) {
        Loaded l = loaded.get();
        if (l == null) {
            throw new Unavailable(failure != null ? failure : closed ? "The in-server embedder is closed." : "The embedding model is still loading.");
        }
        if (!l.facts().sha256().equals(modelSha256)) {
            throw new Refused("the in-server embedder runs a model that is not the pinned one");
        }
        if (l.dimensions() != dimensions) {
            throw new Refused("the in-server model gives " + l.dimensions() + " dimensions, not " + dimensions);
        }
        String prefix = kind == Kind.QUERY ? "query: " : "passage: ";
        List<Callable<Vec>> work = new ArrayList<>(texts.size());
        for (Text t : texts) {
            work.add(() -> vector(l, prefix + t.text()));
        }
        List<Vec> vs;
        if (kind == Kind.QUERY) {
            vs = lanes.query(() -> {
                List<Vec> out = new ArrayList<>(work.size());
                for (Callable<Vec> w : work) {
                    out.add(w.call());
                }
                return out;
            }, patience);
        } else {
            vs = lanes.passages(work);
        }
        List<float[]> vectors = vs.stream().map(Vec::values).toList();
        Embedder.check(vectors, texts.size(), dimensions, "the in-server embedder");
        return new Answer(vectors, (int) vs.stream().filter(Vec::truncated).count(), 0, l.facts());
    }

    private record Vec(float[] values, boolean truncated) {
    }

    /** Token ids of a text that already has its prefix (for the parity test). */
    public E5Tokenizer.Encoding tokens(String prefixed) {
        Loaded l = loaded.get();
        if (l == null) {
            throw new Unavailable(failure != null ? failure : "The embedding model is still loading.");
        }
        return l.tokenizer().encode(prefixed);
    }

    private static Vec vector(Loaded l, String prefixed) throws OrtException {
        E5Tokenizer.Encoding enc = l.tokenizer().encode(prefixed);
        long[] ids = enc.ids();
        int n = ids.length;
        long[] ones = new long[n], zeros = new long[n];
        Arrays.fill(ones, 1L);
        OrtEnvironment env = environment();
        long[] shape = {1, n};
        try (OnnxTensor in = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), shape);
                OnnxTensor mask = OnnxTensor.createTensor(env, LongBuffer.wrap(ones), shape);
                OnnxTensor types = OnnxTensor.createTensor(env, LongBuffer.wrap(zeros), shape);
                OrtSession.Result r = l.session().run(Map.of("input_ids", in, "attention_mask", mask, "token_type_ids", types), Set.of(OUTPUT))) {
            OnnxTensor out = (OnnxTensor) r.get(OUTPUT).orElseThrow();
            long[] os = out.getInfo().getShape();
            int dims = (int) os[2];
            FloatBuffer fb = out.getFloatBuffer();
            return new Vec(pool(fb, (int) os[1], dims), enc.truncated());
        }
    }

    /** Mean over tokens in 64-bit (row by row, as numpy reduces axis 0), scaled to unit length, rounded to 16-bit floats. */
    static float[] pool(FloatBuffer hidden, int tokens, int dims) {
        double[] sum = new double[dims];
        for (int t = 0; t < tokens; t++) {
            int base = t * dims;
            for (int d = 0; d < dims; d++) {
                sum[d] += hidden.get(base + d);
            }
        }
        double square = 0;
        for (int d = 0; d < dims; d++) {
            sum[d] /= tokens;
            square += sum[d] * sum[d];
        }
        double norm = Math.sqrt(square);
        float[] v = new float[dims];
        for (int d = 0; d < dims; d++) {
            v[d] = half(sum[d] / norm);
        }
        return v;
    }

    /** The 16-bit float nearest to {@code x} (ties to even), straight from 64 bits as numpy's {@code astype(float16)} rounds, as a float. */
    static float half(double x) {
        if (Double.isNaN(x)) {
            return Float.NaN;
        }
        double a = Math.abs(x);
        if (a >= 65520.0) {
            return x > 0 ? Float.POSITIVE_INFINITY : Float.NEGATIVE_INFINITY;
        }
        int exp = a < 0x1p-14 ? -14 : Math.getExponent(a);
        double quantum = Math.scalb(1.0, exp - 10);
        return (float) (Math.rint(x / quantum) * quantum);
    }

    /** The vector instructions ONNX Runtime may choose its kernels by, sorted, as the worker reports them; empty where the system does not say. */
    static String cpuIsa() {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/cpuinfo"))) {
                String low = line.toLowerCase(java.util.Locale.ROOT);
                if (low.startsWith("flags") || low.startsWith("features")) {
                    TreeSet<String> out = new TreeSet<>();
                    for (String f : line.split(":", 2)[1].trim().split("\\s+")) {
                        if (f.startsWith("avx") || f.startsWith("amx") || f.startsWith("fma") || f.startsWith("f16c") || f.startsWith("asimd")
                                || f.startsWith("sve") || f.startsWith("bf16") || f.startsWith("i8mm")) {
                            out.add(f);
                        }
                    }
                    return String.join(",", out);
                }
            }
        } catch (IOException | RuntimeException e) {
            // not Linux (Windows, macOS): empty, as the worker reports it there
        }
        return "";
    }

    /**
     * Stops the lanes and closes the session only once both have ended, at most {@link #CLOSE_WAIT} later: closing an {@link OrtSession} while a
     * worker is inside {@code run} frees native memory under it and ends the JVM with SIGSEGV. Calls made meanwhile are Unavailable.
     */
    @Override
    public void close() {
        closed = true;
        Loaded l = loaded.getAndSet(null);
        closeAfter(lanes, CLOSE_WAIT, l == null ? null : l.session());
    }

    /** How long {@link #close} waits for the model calls already running. */
    static final Duration CLOSE_WAIT = Duration.ofSeconds(30);
    private static final System.Logger LOG = System.getLogger(OnnxEmbedder.class.getName());

    /**
     * Ends {@code lanes}, waiting at most {@code wait}, then closes {@code session} (null: none). When a lane is still running after the wait,
     * the session is left open, for the process's exit to reclaim, and one sentence is logged; false then.
     */
    static boolean closeAfter(EmbedLanes lanes, Duration wait, AutoCloseable session) {
        if (!lanes.close(wait)) {
            LOG.log(System.Logger.Level.WARNING, "The embedding model was left open: a call into it was still running " + wait.toSeconds()
                    + " s after the embedder was closed.");
            return false;
        }
        if (session != null) {
            try {
                session.close();
            } catch (Exception ignored) {
                // closing at shutdown
            }
        }
        return true;
    }
}
