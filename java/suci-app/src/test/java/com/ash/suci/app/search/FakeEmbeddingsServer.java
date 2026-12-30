// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.embed.hosted.Canary;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * A stand-in for an OpenAI-compatible embeddings endpoint (S15 §7): the JDK's {@code HttpServer} on 127.0.0.1, port 0, never a real provider and
 * never the network. Its vectors are a deterministic function of the text ({@link #vector}), deliberately not of length one (Sūci scales them).
 * It records every request (headers, body, inputs, the status it gave) and can be scripted, one step per request: 429 with {@code Retry-After},
 * 401, 500, a 307, a slow answer, a wrong count, a wrong size, a zero vector, an error body that echoes the input; and switched to a changed model
 * behind the same name ({@link #changeModel}), which only the canary can see.
 */
public final class FakeEmbeddingsServer implements AutoCloseable {

    /** One request as the server saw it. */
    public record Request(Map<String, List<String>> headers, String body, List<String> inputs, int status) {
        /** Every text of the request, header values included, for "never sent" checks. */
        public String all() {
            return headers + "\n" + body;
        }
    }

    /** What the server does with one request. */
    public record Step(String what, int status, String retryAfter, long millis) {
        public static Step ok() {
            return new Step("ok", 200, null, 0);
        }

        public static Step status(int status) {
            return new Step("status", status, null, 0);
        }

        public static Step busy(int status, String retryAfter) {
            return new Step("status", status, retryAfter, 0);
        }

        /** A 307 to {@code location}. */
        public static Step redirect(String location) {
            return new Step("redirect:" + location, 307, null, 0);
        }

        public static Step slow(long millis) {
            return new Step("ok", 200, null, millis);
        }

        public static Step wrongCount() {
            return new Step("wrong-count", 200, null, 0);
        }

        public static Step wrongSize() {
            return new Step("wrong-size", 200, null, 0);
        }

        public static Step zero() {
            return new Step("zero", 200, null, 0);
        }

        /** A 400 whose body repeats the input, as some providers' errors do. */
        public static Step echo() {
            return new Step("echo", 400, null, 0);
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final int dimensions;
    private final HttpServer server;
    private final ConcurrentLinkedQueue<Step> script = new ConcurrentLinkedQueue<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private volatile boolean changed;

    public FakeEmbeddingsServer(int dimensions) throws IOException {
        this(dimensions, 4);
    }

    /** With {@code threads} to answer on (a timing probe gives it enough that the fake never queues a call the server makes). */
    public FakeEmbeddingsServer(int dimensions, int threads) throws IOException {
        this.dimensions = dimensions;
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(threads));
        server.createContext("/", this::handle);
        server.start();
    }

    /** {@code http://127.0.0.1:<port>}: the base URL; requests go to {@code /v1/embeddings}. */
    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** The next requests' steps, in order; after them every request is answered well. */
    public FakeEmbeddingsServer then(Step... steps) {
        script.addAll(List.of(steps));
        return this;
    }

    /** Answers from now on as another model behind the same name would. */
    public void changeModel(boolean changed) {
        this.changed = changed;
    }

    public List<Request> requests() {
        return List.copyOf(requests);
    }

    /** The texts of every request answered with vectors, in order. */
    public List<String> embedded() {
        List<String> out = new ArrayList<>();
        requests.stream().filter(r -> r.status() == 200).forEach(r -> out.addAll(r.inputs()));
        return out;
    }

    public void clear() {
        requests.clear();
        script.clear();
    }

    /** The vector this server gives a text: a function of the text's SHA-256 (and of the model, when it is changed), not of length one. */
    public static float[] vector(String text, int dimensions, boolean changed) {
        byte[] h;
        try {
            h = MessageDigest.getInstance("SHA-256").digest(((changed ? "changed\u0000" : "") + text).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        SplittableRandom r = new SplittableRandom(ByteBuffer.wrap(h).getLong());
        float[] v = new float[dimensions];
        for (int i = 0; i < dimensions; i++) {
            v[i] = (float) (r.nextDouble() * 2 - 1) * 3;
        }
        return v;
    }

    /** The vector Sūci keeps for a text this server answers: scaled to length one, rounded to 16-bit floats. */
    public static float[] kept(String text, int dimensions) {
        double[] v = new double[dimensions];
        try {
            JsonNode wire = JSON.readTree(JSON.writeValueAsString(vector(text, dimensions, false)));   // as the numbers travel
            for (int i = 0; i < dimensions; i++) {
                v[i] = wire.get(i).doubleValue();
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        double s = 0;
        for (double x : v) {
            s += x * x;
        }
        double n = Math.sqrt(s);
        float[] out = new float[dimensions];
        for (int i = 0; i < dimensions; i++) {
            out[i] = Float.float16ToFloat(Float.floatToFloat16((float) (v[i] / n)));
        }
        return out;
    }

    /** The canary a proposal would store for this server's model (passages, no prefix). */
    public static List<float[]> canary(int dimensions) {
        return Canary.SENTENCES.stream().map(s -> kept(s, dimensions)).toList();
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            List<String> inputs = new ArrayList<>();
            JsonNode req = null;
            try {
                req = JSON.readTree(body);
                req.path("input").forEach(n -> inputs.add(n.asText()));
            } catch (IOException e) {
                // recorded as it came
            }
            Step step = script.poll();
            if (step == null) {
                step = Step.ok();
            }
            if (step.millis() > 0) {
                try {
                    Thread.sleep(step.millis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            requests.add(new Request(Map.copyOf(ex.getRequestHeaders()), body, List.copyOf(inputs), step.status()));
            if (step.what().startsWith("redirect:")) {
                ex.getResponseHeaders().add("Location", step.what().substring("redirect:".length()));
                ex.sendResponseHeaders(307, -1);
                return;
            }
            switch (step.what()) {
                case "status" -> {
                    if (step.retryAfter() != null) {
                        ex.getResponseHeaders().add("Retry-After", step.retryAfter());
                    }
                    send(ex, step.status(), "{\"error\":{\"message\":\"scripted\"}}");
                }
                case "echo" -> send(ex, 400, JSON.writeValueAsString(Map.of("error", Map.of("message", "input too long: " + String.join(" ", inputs)))));
                default -> send(ex, 200, answer(step.what(), inputs, req));
            }
        }
    }

    private String answer(String what, List<String> inputs, JsonNode req) throws IOException {
        int n = what.equals("wrong-count") ? Math.max(0, inputs.size() - 1) : inputs.size();
        int dims = what.equals("wrong-size") ? dimensions + 1 : dimensions;
        List<Map<String, Object>> data = new ArrayList<>();
        long tokens = 0;
        for (int i = n - 1; i >= 0; i--) {                    // out of order on purpose: Sūci puts them back by index
            float[] v = what.equals("zero") ? new float[dims] : vector(inputs.get(i), dims, changed);
            data.add(Map.of("object", "embedding", "index", i, "embedding", v));
            tokens += Math.max(1, inputs.get(i).length() / 4);
        }
        String model = req == null ? "" : req.path("model").asText();
        return JSON.writeValueAsString(Map.of("object", "list", "data", data, "model", model, "usage", Map.of("prompt_tokens", tokens, "total_tokens",
                tokens)));
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
    }

    @Override
    public void close() {
        server.stop(0);
        if (server.getExecutor() instanceof java.util.concurrent.ExecutorService e) {
            e.shutdownNow();
        }
    }
}
