// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A stand-in for llama-server, started as a child exactly as the real one is (only the JDK; Linux and Windows): {@code /health}, and
 * {@code /v1/chat/completions} behind the key read from {@code --api-key-file}. It writes its arguments and the names of its environment
 * variables to its working folder (the node's run folder) for the tests, and never prints a request.
 *
 * <p>{@code --fake-mode}: {@code ok}; {@code never-healthy} (503 for ever); {@code exit-on-load} (ends at once); {@code bad-warmup} (answers
 * text that is not JSON); {@code die-after-N} (ends at the N+1st completion, before answering it); {@code exit-after-warmup} (answers the
 * warm-up, then ends).
 */
public final class FakeLlamaServer {

    private FakeLlamaServer() {
    }

    public static void main(String[] args) throws Exception {
        String mode = "ok", host = null, keyFile = null;
        int port = -1;
        List<String> real = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--fake-mode" -> mode = args[++i];
                case "--host" -> {
                    host = args[++i];
                    real.add("--host");
                    real.add(host);
                }
                case "--port" -> {
                    port = Integer.parseInt(args[++i]);
                    real.add("--port");
                    real.add(String.valueOf(port));
                }
                case "--api-key-file" -> {
                    keyFile = args[++i];
                    real.add("--api-key-file");
                    real.add(keyFile);
                }
                default -> real.add(args[i]);
            }
        }
        Files.write(Path.of("fake-args.txt"), real, StandardCharsets.UTF_8);
        Files.write(Path.of("fake-env.txt"), new TreeSet<>(System.getenv().keySet()), StandardCharsets.UTF_8);
        System.out.println("fake llama-server: mode " + mode);
        if (mode.equals("exit-on-load")) {
            System.exit(3);
        }
        String key = Files.readString(Path.of(keyFile), StandardCharsets.US_ASCII).strip();
        int dieAfter = mode.startsWith("die-after-") ? Integer.parseInt(mode.substring(10)) : -1;
        String m = mode;
        AtomicInteger completions = new AtomicInteger();
        HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getByName(host), port), 0);
        s.createContext("/health", x -> reply(x, m.equals("never-healthy") ? 503 : 200, "{\"status\":\"ok\"}"));
        s.createContext("/v1/chat/completions", x -> {
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (!("Bearer " + key).equals(x.getRequestHeaders().getFirst("Authorization"))) {
                reply(x, 401, "{\"error\":{\"message\":\"Invalid API Key\"}}");
                return;
            }
            int n = completions.incrementAndGet();
            if (dieAfter >= 0 && n > dieAfter) {
                Runtime.getRuntime().halt(9);
            }
            String content = m.equals("bad-warmup") ? "hello" : body.contains("\"warmup\"") ? "{\"ok\":true}" : "{\"items\":[],\"dropped\":0}";
            String json = "{\"choices\":[{\"message\":{\"content\":" + quote(content) + "},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":5},\"system_fingerprint\":\"b13368-fake\"}";
            reply(x, 200, json);
            if (m.equals("exit-after-warmup") && body.contains("\"warmup\"")) {
                Runtime.getRuntime().halt(4);                       // a good warm-up answer, then gone
            }
        });
        s.start();
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static void reply(HttpExchange x, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(status, b.length);
        x.getResponseBody().write(b);
        x.close();
    }
}
