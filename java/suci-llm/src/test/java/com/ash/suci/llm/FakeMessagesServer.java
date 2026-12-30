// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * The Anthropic Messages API as a test needs it (S15 §7): the JDK's HttpServer on a loopback address and a port the system picks, so no test
 * reaches a real provider or the network. It records every request (path, headers, body) and answers from a script: a message, a refusal, a
 * changed model, 429 or 529 with Retry-After, 401, 500 with a body that echoes the input, a 307 to another path, a slow answer. Requests to
 * {@code /elsewhere} (where a 307 points) are recorded apart, so a test can prove nothing followed it. Public, and in suci-llm's test jar, so
 * suci-app's leakage v9 can record what its server would send (S15 review L13).
 */
public final class FakeMessagesServer implements AutoCloseable {

    static final ObjectMapper JSON = new ObjectMapper();

    /** One request as it arrived; header names in lower case. */
    public record Recorded(String path, Map<String, String> headers, String body) {
        public JsonNode json() {
            try {
                return JSON.readTree(body);
            } catch (IOException e) {
                throw new IllegalStateException("the request was not JSON", e);
            }
        }
    }

    /** One scripted answer: an HTTP status, a body, extra headers, and how long to wait before answering. */
    public record Step(int status, String body, Map<String, String> headers, long delayMillis) {
    }

    private final HttpServer server;
    private final Function<Recorded, Step> answer;
    public final ConcurrentLinkedQueue<Recorded> requests = new ConcurrentLinkedQueue<>();
    public final ConcurrentLinkedQueue<Recorded> elsewhere = new ConcurrentLinkedQueue<>();

    private FakeMessagesServer(Function<Recorded, Step> answer) throws IOException {
        this.answer = answer;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/messages", ex -> handle(ex, requests, true));
        server.createContext("/elsewhere", ex -> handle(ex, elsewhere, false));
        server.start();
    }

    /** Answers in turn from {@code steps}; the last one repeats. */
    public static FakeMessagesServer scripted(Step... steps) throws IOException {
        List<Step> script = List.of(steps);
        AtomicInteger n = new AtomicInteger();
        return new FakeMessagesServer(r -> script.get(Math.min(n.getAndIncrement(), script.size() - 1)));
    }

    /** Answers each request with what {@code answer} makes of it. */
    public static FakeMessagesServer answering(Function<Recorded, Step> answer) throws IOException {
        return new FakeMessagesServer(answer);
    }

    /** The base URL, for {@code suci.llm.provider.<name>.base-url}. */
    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** A message whose one text block is {@code text}, from {@code model}, with {@code stopReason}. */
    public static Step message(String model, String text, String stopReason, int in, int out) {
        ObjectNode m = JSON.createObjectNode();
        m.put("id", "msg_test");
        m.put("type", "message");
        m.put("role", "assistant");
        if (model != null) {
            m.put("model", model);
        }
        ObjectNode block = m.putArray("content").addObject();
        block.put("type", "text");
        block.put("text", text);
        m.put("stop_reason", stopReason);
        m.putNull("stop_sequence");
        m.putObject("usage").put("input_tokens", in).put("output_tokens", out);
        return new Step(200, m.toString(), Map.of(), 0);
    }

    /**
     * The JSON Schema keywords the provider's structured output takes (its documented schema rules, 2026-12-30); {@code minItems} only 0 or 1.
     * Anything else the real provider refuses with a 400, or accepts without enforcing; this fake refuses it (review B1).
     */
    static final java.util.Set<String> SCHEMA_KEYWORDS = java.util.Set.of("type", "properties", "required", "additionalProperties", "items", "enum",
            "const", "anyOf", "allOf", "$ref", "$defs", "definitions", "default", "format", "pattern", "minItems", "description", "title");

    /** The keywords of {@code schema} (at any depth) that are not in {@link #SCHEMA_KEYWORDS}, or a {@code minItems} above 1. */
    static List<String> offList(JsonNode schema) {
        List<String> out = new ArrayList<>();
        walk(schema, out);
        return out;
    }

    private static void walk(JsonNode node, List<String> out) {
        if (node == null || !node.isObject()) {
            return;
        }
        node.fieldNames().forEachRemaining(k -> {
            JsonNode v = node.get(k);
            if (!SCHEMA_KEYWORDS.contains(k) || k.equals("minItems") && v.asInt() > 1) {
                out.add(k);
            }
            switch (k) {
                case "properties", "$defs", "definitions" -> v.forEach(child -> walk(child, out));
                case "items" -> walk(v, out);
                case "anyOf", "allOf" -> v.forEach(child -> walk(child, out));
                default -> {
                }
            }
        });
    }

    /** Answers {@code ok}, or a 400 when the request's schema holds a keyword the provider would refuse. */
    static FakeMessagesServer strict(Step ok) throws IOException {
        return answering(r -> {
            JsonNode schema = r.json().path("output_config").path("format").path("schema");
            return offList(schema).isEmpty() ? ok : status(400, "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\"}}", null);
        });
    }

    /** An error answer; {@code retryAfter} null for none. */
    public static Step status(int status, String body, String retryAfter) {
        return new Step(status, body, retryAfter == null ? Map.of() : Map.of("Retry-After", retryAfter), 0);
    }

    /** A 307 to {@code /elsewhere} on this server. */
    public Step redirect() {
        return new Step(307, "", Map.of("Location", url() + "/elsewhere"), 0);
    }

    private void handle(HttpExchange ex, ConcurrentLinkedQueue<Recorded> into, boolean scripted) throws IOException {
        Map<String, String> headers = new TreeMap<>();
        ex.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), String.join(",", v)));
        Recorded r = new Recorded(ex.getRequestURI().getPath(), headers, new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        into.add(r);
        Step step = scripted ? answer.apply(r) : new Step(200, "{}", Map.of(), 0);
        if (step.delayMillis() > 0) {
            try {
                Thread.sleep(step.delayMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] b = step.body().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        step.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
        ex.sendResponseHeaders(step.status(), b.length == 0 ? -1 : b.length);
        if (b.length > 0) {
            ex.getResponseBody().write(b);
        }
        ex.close();
    }

    /** Every request body, joined: what a leakage check searches. */
    public String everythingSent() {
        List<String> all = new ArrayList<>();
        requests.forEach(r -> all.add(r.path() + "\n" + r.body()));
        return String.join("\n", all);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
