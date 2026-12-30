// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code suci-admin search …} (S15 §3, §6) against a loopback server that records each request and answers as the API does: the paths,
 * methods and bodies sent; a re-embed with and without {@code --under}; the list with coverage; a switch proposed; a drop that asks again while
 * the server says {@code more}; and misuse (exit 2) without a request.
 */
class SearchCommandsTest {

    record Seen(String method, String path, String body) {
    }

    record Run(int code, String out, String err) {
    }

    HttpServer server;
    final List<Seen> seen = new CopyOnWriteArrayList<>();
    final AtomicInteger drops = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = ex.getRequestURI().getRawPath() + (ex.getRequestURI().getRawQuery() == null ? "" : "?" + ex.getRequestURI().getRawQuery());
            seen.add(new Seen(ex.getRequestMethod(), path, body));
            String answer;
            int status = 200;
            if (path.startsWith("/api/v1/search/reindex")) {
                answer = "{\"model\":\"m-1024\",\"under\":[\"ou=Risk,o=Bank\"],\"queued\":7}";
            } else if (path.startsWith("/api/v1/search/models?") || path.equals("/api/v1/search/models")) {
                answer = "{\"models\":[{\"modelId\":\"multilingual-e5-small\",\"kind\":\"file\",\"dimensions\":384,\"inUse\":true,\"residency\":\"local\",\"host\":null,"
                        + "\"coveragePercent\":100.0,\"passagesAllowed\":10,\"covered\":10,\"tokensEstimated\":0},{\"modelId\":\"m-1024\",\"kind\":\"hosted\","
                        + "\"dimensions\":1024,\"inUse\":false,\"residency\":\"bank-cloud\",\"host\":\"gw.bank.example\",\"coveragePercent\":42.5,"
                        + "\"passagesAllowed\":8,\"covered\":3,\"tokensEstimated\":900}]}";
            } else if (path.endsWith("/use")) {
                status = 202;
                answer = "{\"changeId\":\"0b7c2a51-1f7e-4c1e-9a43-2f1f4b2d9e10\",\"kind\":\"search.model.set\",\"state\":\"PROPOSED\"}";
            } else if (path.endsWith("/drop-vectors")) {
                boolean more = drops.incrementAndGet() < 3;
                answer = "{\"model\":\"old\",\"dropped\":20000,\"more\":" + more + "}";
            } else {
                status = 404;
                answer = "{\"detail\":\"There is no such door.\"}";
            }
            byte[] b = answer.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    Run run(String... argv) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        int code = SuciAdmin.run(argv, Map.of("SUCI_SERVER", url, "SUCI_KEY", "test-key"), Path.of("/nonexistent/admin.properties"),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aReembedIsPostedWithItsModelAndNode() {
        Run r = run("search", "reindex", "--model", "m-1024", "--under", "ou=Risk,o=Bank");
        assertEquals(0, r.code(), r.err());
        assertEquals(1, seen.size());
        assertEquals("POST", seen.getFirst().method());
        assertEquals("/api/v1/search/reindex", seen.getFirst().path());
        assertTrue(seen.getFirst().body().contains("\"model\":\"m-1024\"") && seen.getFirst().body().contains("\"under\":\"ou=Risk,o=Bank\""),
                seen.getFirst().body());
        assertTrue(r.out().contains("queued 7 Editions to be embedded with m-1024 under ou=Risk,o=Bank"), r.out());
    }

    @Test
    void withoutUnderTheServerChoosesTheLibraries() {
        assertEquals(0, run("search", "reindex", "--model", "m-1024").code());
        assertTrue(!seen.getFirst().body().contains("under"), seen.getFirst().body());
    }

    @Test
    void theListShowsTheModelInUseAndCoverage() {
        Run r = run("search", "model", "list", "--coverage");
        assertEquals(0, r.code(), r.err());
        assertEquals("GET", seen.getFirst().method());
        assertEquals("/api/v1/search/models?coverage=true", seen.getFirst().path());
        assertTrue(r.out().lines().anyMatch(l -> l.startsWith("* multilingual-e5-small")), r.out());
        assertTrue(r.out().contains("bank-cloud at gw.bank.example  42.5% of 8 passages, ~900 tokens to go"), r.out());
        run("search", "model", "list");
        assertEquals("/api/v1/search/models", seen.get(1).path(), "no coverage unless asked: it counts every passage");
    }

    @Test
    void aSwitchIsProposedAndWaitsForASecondApprover() {
        Run r = run("search", "model", "use", "m-1024", "--reason", "the bank's gateway model");
        assertEquals(0, r.code(), r.err());
        assertEquals("/api/v1/search/models/m-1024/use", seen.getFirst().path());
        assertTrue(seen.getFirst().body().contains("the bank's gateway model"));
        assertTrue(r.out().contains("waits for a second approver"), r.out());
    }

    @Test
    void aDropAsksAgainWhileTheServerSaysMore() {
        Run r = run("search", "model", "drop-vectors", "old");
        assertEquals(0, r.code(), r.err());
        assertEquals(3, seen.size());
        assertTrue(seen.stream().allMatch(s -> s.method().equals("POST") && s.path().equals("/api/v1/search/models/old/drop-vectors")));
        assertTrue(r.out().contains("dropped 60000 vectors of old"), r.out());
    }

    @Test
    void misuseSendsNothing() {
        assertEquals(2, run("search").code());
        assertEquals(2, run("search", "reindex").code(), "--model is needed");
        assertEquals(2, run("search", "model", "frob").code());
        assertEquals(2, run("search", "model", "use").code(), "ID is needed");
        assertEquals(2, run("search", "rebuild").code());
        assertEquals(0, seen.size());
    }
}
