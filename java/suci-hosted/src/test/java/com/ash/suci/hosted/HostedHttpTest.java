// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.hosted;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The connection off the host (S15 §5), against servers on the loopback address only: the key in its header and nowhere else, a provider's
 * error body never kept, Retry-After read, a redirect refused with nothing sent to where it points, a deadline, a protocol header that would
 * replace the key refused, plain http only to loopback addresses, and TLS against a certificate made in the test.
 */
class HostedHttpTest {

    static final String KEY = "sk-test-key-6f1d2c";
    static final String ECHO = "ECHOED-INPUT-confidential-passage";

    /** One request as a server saw it. */
    record Seen(String method, String path, Map<String, List<String>> headers, String body) {
    }

    final List<HttpServer> servers = new CopyOnWriteArrayList<>();

    @TempDir
    Path dir;

    @AfterEach
    void stop() {
        servers.forEach(s -> s.stop(0));
    }

    /** A plain server on 127.0.0.1, port 0, answering every request with {@code answer}; returns its base URL. */
    String serve(List<Seen> seen, Consumer<HttpExchange> answer) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        s.createContext("/", ex -> {
            try (ex) {
                seen.add(new Seen(ex.getRequestMethod(), ex.getRequestURI().toString(), Map.copyOf(ex.getRequestHeaders()),
                        new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                answer.accept(ex);
            }
        });
        s.start();
        servers.add(s);
        return "http://127.0.0.1:" + s.getAddress().getPort();
    }

    static void reply(HttpExchange ex, int status, String body, String... headers) {
        try {
            for (int i = 0; i < headers.length; i += 2) {
                ex.getResponseHeaders().add(headers[i], headers[i + 1]);
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
            if (b.length > 0) {
                ex.getResponseBody().write(b);
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static HostedSettings settings(String base, String header, String key) {
        return new HostedSettings(URI.create(base + "/v1/embeddings"), "local", Secret.of(key), header, null, null, null, null);
    }

    static HostedHttp open(HostedSettings s) throws HostedException {
        return HostedHttp.open(s, Duration.ofSeconds(2));
    }

    @Test
    void theBodyGoesOutAsJsonWithTheKeyInItsHeaderOnly() throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        String base = serve(seen, ex -> reply(ex, 200, "{\"ok\":true}"));
        try (HostedHttp http = open(settings(base, "Authorization", KEY))) {
            HostedHttp.Response r = http.post("{\"input\":[\"a\"]}", Map.of("x-protocol-version", "1"), Duration.ofSeconds(5));
            assertEquals(200, r.status());
            assertEquals("{\"ok\":true}", r.body());
            assertEquals("127.0.0.1", http.host());
        }
        Seen s = seen.getFirst();
        assertEquals("POST", s.method());
        assertEquals("/v1/embeddings", s.path());
        assertEquals("{\"input\":[\"a\"]}", s.body());
        assertEquals(List.of("Bearer " + KEY), s.headers().get("Authorization"));
        assertEquals(List.of("application/json"), s.headers().get("Content-type"));
        assertEquals(List.of("1"), s.headers().get("X-protocol-version"));
        long carrying = s.headers().values().stream().flatMap(List::stream).filter(v -> v.contains(KEY)).count();
        assertEquals(1, carrying, "the key is in one header and no other");
    }

    @Test
    void anotherHeaderNameCarriesTheKeyAsItIs() throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        String base = serve(seen, ex -> reply(ex, 200, "{}"));
        try (HostedHttp http = open(settings(base, "api-key", KEY))) {
            http.post("{}", Map.of(), Duration.ofSeconds(5));
        }
        assertEquals(List.of(KEY), seen.getFirst().headers().get("Api-key"));
        assertNull(seen.getFirst().headers().get("Authorization"));
    }

    @Test
    void aProtocolHeaderCannotReplaceTheKeyOrNameAPerson() throws Exception {
        String base = serve(new CopyOnWriteArrayList<>(), ex -> reply(ex, 200, "{}"));
        try (HostedHttp http = open(settings(base, "x-api-key", KEY))) {
            for (String h : List.of("x-api-key", "X-API-KEY", "Authorization", "Cookie", "Content-Type", "Host", "bad header")) {
                assertThrows(IllegalArgumentException.class, () -> http.post("{}", Map.of(h, "v"), Duration.ofSeconds(5)), h);
            }
            assertThrows(IllegalArgumentException.class, () -> http.post("{}", Map.of("x-version", "1\r\nx-evil: 1"), Duration.ofSeconds(5)));
        }
    }

    @Test
    void aBusyAnswerCarriesItsRetryAfterAndNeverTheProvidersBody() throws Exception {
        String base = serve(new CopyOnWriteArrayList<>(), ex -> reply(ex, 429, "{\"error\":\"" + ECHO + " " + KEY + "\"}", "Retry-After", "7"));
        try (HostedHttp http = open(settings(base, "Authorization", KEY))) {
            HostedException e = assertThrows(HostedException.class, () -> http.post("{\"input\":[\"" + ECHO + "\"]}", Map.of(), Duration.ofSeconds(5)));
            assertEquals(HostedException.Kind.UNAVAILABLE, e.kind());
            assertEquals(429, e.status());
            assertEquals(Duration.ofSeconds(7), e.retryAfter());
            assertClean(e);
        }
    }

    @Test
    void eachStatusHasItsKind() throws Exception {
        for (int[] c : new int[][] {{401, 0}, {403, 0}, {500, 1}, {503, 1}, {400, 2}, {404, 2}, {413, 2}, {504, 3}}) {
            String base = serve(new CopyOnWriteArrayList<>(), ex -> reply(ex, c[0], ECHO));
            try (HostedHttp http = open(settings(base, "Authorization", KEY))) {
                HostedException e = assertThrows(HostedException.class, () -> http.post("{}", Map.of(), Duration.ofSeconds(5)));
                HostedException.Kind want = List.of(HostedException.Kind.UNAUTHORIZED, HostedException.Kind.UNAVAILABLE, HostedException.Kind.REFUSED,
                        HostedException.Kind.TIMEOUT).get(c[1]);
                assertEquals(want, e.kind(), "HTTP " + c[0]);
                assertEquals(c[0], e.status());
                assertClean(e);
            }
        }
    }

    @Test
    void aRedirectIsRefusedAndNothingIsSentWhereItPoints() throws Exception {
        List<Seen> elsewhere = new CopyOnWriteArrayList<>();
        String other = serve(elsewhere, ex -> reply(ex, 200, "{}"));
        String base = serve(new CopyOnWriteArrayList<>(), ex -> reply(ex, 307, "", "Location", other + "/v1/embeddings"));
        try (HostedHttp http = open(settings(base, "Authorization", KEY))) {
            HostedException e = assertThrows(HostedException.class, () -> http.post("{\"input\":[\"" + ECHO + "\"]}", Map.of(), Duration.ofSeconds(5)));
            assertEquals(HostedException.Kind.REFUSED, e.kind());
            assertEquals(307, e.status());
            assertTrue(e.getMessage().contains("never followed"), e.getMessage());
        }
        assertEquals(List.of(), elsewhere, "nothing reached the address the redirect named");
    }

    @Test
    void aSlowAnswerIsATimeout() throws Exception {
        String base = serve(new CopyOnWriteArrayList<>(), ex -> {
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            reply(ex, 200, "{}");
        });
        try (HostedHttp http = open(settings(base, "Authorization", KEY))) {
            long t0 = System.nanoTime();
            HostedException e = assertThrows(HostedException.class, () -> http.post("{}", Map.of(), Duration.ofMillis(300)));
            assertEquals(HostedException.Kind.TIMEOUT, e.kind());
            assertTrue(System.nanoTime() - t0 < Duration.ofMillis(1_500).toNanos(), "the deadline holds");
        }
    }

    @Test
    void nothingListeningIsUnavailableInOneSentence() throws Exception {
        String base = serve(new CopyOnWriteArrayList<>(), ex -> reply(ex, 200, "{}"));
        servers.getFirst().stop(0);
        try (HostedHttp http = open(settings(base, "Authorization", KEY))) {
            HostedException e = assertThrows(HostedException.class, () -> http.post("{}", Map.of(), Duration.ofSeconds(2)));
            assertEquals(HostedException.Kind.UNAVAILABLE, e.kind());
            assertEquals(0, e.status());
            assertClean(e);
        }
    }

    @Test
    void plainHttpOnlyToAnAddressThatIsThisHost() {
        assertThrows(IllegalArgumentException.class, () -> settings("http://10.1.2.3:8080", "Authorization", null), "refused by the settings");
        HostedException e = assertThrows(HostedException.class, () -> HostedHttp.requireLoopback("10.1.2.3"));
        assertEquals(HostedException.Kind.CONFIG, e.kind());
        assertTrue(e.getMessage().contains("only https may leave it"), e.getMessage());
        assertDoesNotThrow(() -> HostedHttp.requireLoopback("127.0.0.1"));
        assertDoesNotThrow(() -> HostedHttp.requireLoopback("[::1]"));
    }

    static void assertDoesNotThrow(org.junit.jupiter.api.function.Executable e) {
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(e);
    }

    @Test
    void tlsTrustsTheJdksStoreAndTheCaFileAndNothingElse() throws Exception {
        Path store = dir.resolve("server.p12"), ca = dir.resolve("ca.pem");
        keytool("-genkeypair", "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", "changeit", "-alias", "server", "-keyalg", "EC",
                "-groupname", "secp256r1", "-dname", "CN=localhost", "-ext", "san=ip:127.0.0.1,dns:localhost", "-validity", "2");
        keytool("-exportcert", "-rfc", "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", "changeit", "-alias", "server", "-file",
                ca.toString());
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            ks.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        SSLContext server = SSLContext.getInstance("TLS");
        server.init(kmf.getKeyManagers(), null, null);
        HttpsServer s = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        s.setHttpsConfigurator(new HttpsConfigurator(server));
        List<Seen> seen = new CopyOnWriteArrayList<>();
        s.createContext("/", ex -> {
            try (ex) {
                seen.add(new Seen(ex.getRequestMethod(), ex.getRequestURI().toString(), Map.of(), new String(ex.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8)));
                reply(ex, 200, "{\"tls\":true}");
            }
        });
        s.start();
        servers.add(s);
        URI endpoint = URI.create("https://127.0.0.1:" + s.getAddress().getPort() + "/v1/embeddings");

        HostedSettings untrusted = new HostedSettings(endpoint, "local", Secret.of(KEY), "Authorization", null, null, null, null);
        try (HostedHttp http = open(untrusted)) {
            HostedException e = assertThrows(HostedException.class, () -> http.post("{\"input\":[\"" + ECHO + "\"]}", Map.of(), Duration.ofSeconds(5)));
            assertEquals(HostedException.Kind.UNAVAILABLE, e.kind());
            assertClean(e);
        }
        assertEquals(List.of(), seen, "nothing was sent before the certificate was trusted");

        HostedSettings trusted = new HostedSettings(endpoint, "local", Secret.of(KEY), "Authorization", ca, null, null, null);
        try (HostedHttp http = open(trusted)) {
            assertEquals("{\"tls\":true}", http.post("{}", Map.of(), Duration.ofSeconds(5)).body());
        }
        assertEquals(1, seen.size());
    }

    @Test
    void aCaFileThatCannotBeUsedStopsTheCallerAtOpen() throws Exception {
        Path bad = Files.writeString(dir.resolve("bad.pem"), "not a certificate");
        HostedSettings s = new HostedSettings(URI.create("https://gw.bank.example/v1/embeddings"), "bank-cloud", null, "Authorization", bad, null, null,
                null);
        HostedException e = assertThrows(HostedException.class, () -> open(s));
        assertEquals(HostedException.Kind.CONFIG, e.kind());
        Path missing = dir.resolve("missing.pem");
        HostedSettings m = new HostedSettings(URI.create("https://gw.bank.example/v1/embeddings"), "bank-cloud", null, "Authorization", missing, null,
                null, null);
        assertEquals(HostedException.Kind.CONFIG, assertThrows(HostedException.class, () -> open(m)).kind());
    }

    /** Sūci's one sentence: no body, no key, no path. */
    static void assertClean(HostedException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String m = String.valueOf(t.getMessage());
            assertFalse(m.contains(ECHO), "the provider's body or the input is not in: " + m);
            assertFalse(m.contains(KEY), "the key is not in: " + m);
            if (t == e) {
                assertFalse(m.contains("/v1/embeddings"), "the path is not in: " + m);
                assertTrue(m.endsWith(".") && m.indexOf(". ") < 0, "one sentence: " + m);
            }
        }
    }

    static void keytool(String... args) throws Exception {
        Path tool = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool");
        List<String> cmd = new java.util.ArrayList<>(List.of(tool.toString()));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), out);
    }
}
