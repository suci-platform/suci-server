// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.hosted;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Hosted settings (S15 §5): off unless an endpoint is named; https off the host, plain http only to a loopback address; a residency always; the
 * key masked wherever the settings are printed; and the status rules every caller shares.
 */
class HostedSettingsTest {

    static final String P = "suci.search.embed.hosted.";
    static final String PATH = "/v1/embeddings";

    static Optional<HostedSettings> settings(Map<String, String> m) {
        return HostedSettings.from(P, PATH, m::get);
    }

    static Map<String, String> with(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(P + kv[i], kv[i + 1]);
        }
        return m;
    }

    static String refusal(Map<String, String> m) {
        return assertThrows(IllegalArgumentException.class, () -> settings(m)).getMessage();
    }

    @Test
    void nothingIsHostedUnlessAnEndpointIsNamed() {
        assertEquals(Optional.empty(), settings(Map.of()), "off by default");
        assertEquals(Optional.empty(), settings(with("api-key", "k", "residency", "external", "proxy", "p:1")), "a key alone opens nothing");
        assertEquals(Optional.empty(), settings(with("base-url", "  ")), "blank is unset");
    }

    @Test
    void anHttpsEndpointWithItsKeyInTheHeaderAndNowhereElse() {
        HostedSettings s = settings(with("base-url", "https://gw.bank.example/", "residency", "bank-cloud", "api-key", "sk-secret-1")).orElseThrow();
        assertEquals(URI.create("https://gw.bank.example/v1/embeddings"), s.endpoint());
        assertEquals("gw.bank.example", s.host());
        assertTrue(s.leavesHost());
        assertEquals("bank-cloud", s.residency());
        assertEquals("Authorization", s.authHeader());
        assertEquals("Bearer sk-secret-1", s.authValue());
        assertFalse(s.toString().contains("sk-secret-1"), s.toString());
        assertTrue(s.toString().contains(Secret.MASK));
        assertEquals(Secret.MASK, String.valueOf(s.apiKey()));
        assertNull(s.caFile());
        assertNull(s.proxy());

        HostedSettings azure = settings(with("base-url", "https://x.openai.azure.com", "path", "openai/deployments/e/embeddings?api-version=2024-10-21",
                "residency", "bank-cloud", "api-key", "k", "auth-header", "api-key")).orElseThrow();
        assertEquals("https://x.openai.azure.com/openai/deployments/e/embeddings?api-version=2024-10-21", azure.endpoint().toString());
        assertEquals("k", azure.authValue(), "any other header carries the key as it is");
        assertNull(settings(with("base-url", "http://127.0.0.1:8080", "residency", "local")).orElseThrow().authValue(), "no key: no header");
    }

    @Test
    void plainHttpOnlyToThisHost() {
        for (String url : new String[] {"http://127.0.0.1:8080", "http://localhost:8080", "http://[::1]:8080", "http://127.9.9.9"}) {
            HostedSettings s = settings(with("base-url", url, "residency", "local")).orElseThrow();
            assertFalse(s.leavesHost(), url);
        }
        assertEquals(P + "base-url uses plain http to gw.bank.example, which is not this host; only https may leave it.",
                refusal(with("base-url", "http://gw.bank.example", "residency", "local")));
        assertEquals(P + "base-url uses plain http to 10.0.0.5, which is not this host; only https may leave it.",
                refusal(with("base-url", "http://10.0.0.5:80", "residency", "local")));
        assertEquals(P + "base-url is an https URL with a host.", refusal(with("base-url", "ftp://gw.bank.example", "residency", "local")));
        assertEquals(P + "base-url is an https URL with a host.", refusal(with("base-url", "gw.bank.example", "residency", "local")));
    }

    @Test
    void aUrlCarriesNoUserQueryOrFragment() {
        for (String url : new String[] {"https://u:p@gw.example", "https://gw.example?key=k", "https://gw.example#x"}) {
            assertTrue(refusal(with("base-url", url, "residency", "external")).startsWith(P + "base-url carries no user, query or fragment"), url);
        }
    }

    @Test
    void aResidencyIsAlwaysSaid() {
        assertEquals(P + "residency is required, and is local, bank-cloud or external.", refusal(with("base-url", "https://gw.example")));
        assertEquals(P + "residency is required, and is local, bank-cloud or external.",
                refusal(with("base-url", "https://gw.example", "residency", "cloud")));
    }

    @Test
    void theKeyComesFromItsFileTwinAsEveryOtherSecret(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("key.txt");
        Files.writeString(f, "sk-from-file\nsecond line\n", StandardCharsets.UTF_8);
        HostedSettings s = settings(with("base-url", "https://gw.example", "residency", "external", "api-key-file", f.toString(), "api-key", "ignored"))
                .orElseThrow();
        assertEquals("Bearer sk-from-file", s.authValue(), "the twin wins and only its first line is the key");
        String missing = assertThrows(IllegalArgumentException.class, () -> settings(with("base-url", "https://gw.example", "residency", "external",
                "api-key-file", dir.resolve("absent").toString()))).getMessage();
        assertFalse(missing.contains("sk-"), missing);
    }

    @Test
    void anEmptyKeyFileIsRefusedNotSentWithout(@TempDir Path dir) throws Exception {
        Path empty = Files.writeString(dir.resolve("empty.key"), "\nsk-on-line-two\n", StandardCharsets.UTF_8);
        assertEquals(P + "api-key-file names a file whose first line is empty.", refusal(with("base-url", "https://gw.example", "residency", "external",
                "api-key-file", empty.toString())));
        assertNull(settings(with("base-url", "https://gw.example", "residency", "local")).orElseThrow().apiKey(), "no key named: none, as a loopback server");
    }

    /** B1: the record built in code is held to the same rules as one read from the settings (HostedHttp.open takes any HostedSettings). */
    @Test
    void theRecordItselfKeepsTheRules() {
        Secret key = Secret.of("sk-direct");
        assertEquals("A hosted endpoint uses plain http to anywhere.example, which is not this host; only https may leave it.",
                assertThrows(IllegalArgumentException.class, () -> direct("http://anywhere.example/v1/embeddings", "Authorization")).getMessage());
        assertEquals("A hosted endpoint is an https URL with a host.", assertThrows(IllegalArgumentException.class, () -> direct("ftp://gw.example/x",
                "Authorization")).getMessage());
        assertEquals("A hosted endpoint is an https URL with a host.", assertThrows(IllegalArgumentException.class, () -> direct("https:///x",
                "Authorization")).getMessage());
        assertEquals("A hosted endpoint carries no user or fragment.", assertThrows(IllegalArgumentException.class, () -> direct("https://u:p@gw.example/x",
                "Authorization")).getMessage());
        assertEquals("A hosted endpoint carries no user or fragment.", assertThrows(IllegalArgumentException.class, () -> direct("https://gw.example/x#f",
                "Authorization")).getMessage());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> direct("https://gw.example/x", "Host")).getMessage()
                .startsWith("A hosted endpoint's key"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> direct("https://gw.example/x", "x api key")).getMessage().startsWith("A hosted"));
        assertThrows(IllegalArgumentException.class, () -> new HostedSettings(URI.create("https://gw.example/x"), "cloud", key, "Authorization", null, null,
                null, null));
        assertThrows(IllegalArgumentException.class, () -> new HostedSettings(URI.create("https://gw.example/x"), "local", key, "Authorization", null,
                Path.of("c.pem"), null, null));
        assertEquals("127.0.0.1", direct("http://127.0.0.1:8000/v1/embeddings", "Authorization").host(), "plain http to this host");
        assertFalse(direct("http://[::1]:8000/v1/embeddings", "Authorization").leavesHost());
        HostedSettings azure = direct("https://bank.openai.azure.com/openai/deployments/te3/embeddings?api-version=2024-10-21", "api-key");
        assertEquals("api-version=2024-10-21", azure.endpoint().getRawQuery(), "a query that comes with the path is the endpoint's own");
        assertTrue(azure.leavesHost());
        assertFalse(azure.toString().contains("sk-direct"), azure.toString());
    }

    static HostedSettings direct(String endpoint, String header) {
        return new HostedSettings(URI.create(endpoint), "bank-cloud", Secret.of("sk-direct"), header, null, null, null, null);
    }

    @Test
    void headersFilesAndProxy(@TempDir Path dir) {
        assertTrue(refusal(with("base-url", "https://gw.example", "residency", "local", "auth-header", "Host")).startsWith(P + "auth-header"));
        assertTrue(refusal(with("base-url", "https://gw.example", "residency", "local", "auth-header", "x api key")).startsWith(P + "auth-header"));
        assertEquals("x-api-key", settings(with("base-url", "https://gw.example", "residency", "local", "auth-header", "x-api-key")).orElseThrow().authHeader());
        assertEquals(P + "client-cert-file and " + P + "client-key-file are set together or not at all.",
                refusal(with("base-url", "https://gw.example", "residency", "local", "client-cert-file", dir.resolve("c.pem").toString())));
        HostedSettings tls = settings(with("base-url", "https://gw.example", "residency", "local", "ca-file", dir.resolve("ca.pem").toString(),
                "client-cert-file", dir.resolve("c.pem").toString(), "client-key-file", dir.resolve("k.pem").toString(), "proxy", "proxy.bank:3128"))
                .orElseThrow();
        assertEquals(dir.resolve("ca.pem"), tls.caFile(), "a path as the system writes it, Windows included");
        assertEquals("proxy.bank", tls.proxy().getHostString());
        assertEquals(3128, tls.proxy().getPort());
        assertTrue(tls.proxy().isUnresolved(), "nothing is looked up at start");
        assertEquals(P + "proxy is host:port.", refusal(with("base-url", "https://gw.example", "residency", "local", "proxy", "proxy.bank")));
        assertEquals(P + "proxy is host:port.", refusal(with("base-url", "https://gw.example", "residency", "local", "proxy", "proxy.bank:0")));
    }

    @Test
    void residencyClassesNearestFirst() {
        assertTrue(Residencies.within("local", "bank-cloud"));
        assertTrue(Residencies.within("bank-cloud", "bank-cloud"));
        assertFalse(Residencies.within("external", "bank-cloud"));
        assertEquals(2, Residencies.rank("external"));
        assertThrows(IllegalArgumentException.class, () -> Residencies.of("cloud"));
        assertThrows(IllegalArgumentException.class, () -> Residencies.of(null));
    }

    @Test
    void whatEachStatusMeans() {
        assertEquals(HostedException.Kind.UNAVAILABLE, HostedException.kindOf(429));
        assertEquals(HostedException.Kind.UNAVAILABLE, HostedException.kindOf(503));
        assertEquals(HostedException.Kind.UNAVAILABLE, HostedException.kindOf(500));
        assertEquals(HostedException.Kind.UNAUTHORIZED, HostedException.kindOf(401));
        assertEquals(HostedException.Kind.UNAUTHORIZED, HostedException.kindOf(403));
        assertEquals(HostedException.Kind.TIMEOUT, HostedException.kindOf(504));
        assertEquals(HostedException.Kind.REFUSED, HostedException.kindOf(307), "a redirect is never followed");
        assertEquals(HostedException.Kind.REFUSED, HostedException.kindOf(400));
        assertEquals(HostedException.Kind.REFUSED, HostedException.kindOf(413));
        assertThrows(IllegalArgumentException.class, () -> HostedException.kindOf(200));
        Instant now = Instant.parse("2026-12-30T12:00:00Z");
        assertEquals(Duration.ofSeconds(7), HostedException.retryAfter("7", now));
        assertEquals(Duration.ofSeconds(30), HostedException.retryAfter("Wed, 30 Dec 2026 12:00:30 GMT", now));
        assertNull(HostedException.retryAfter("soon", now));
        assertNull(HostedException.retryAfter(null, now));
        HostedException e = new HostedException(HostedException.Kind.UNAVAILABLE, 429, Duration.ofSeconds(7), "The provider answered HTTP 429.");
        assertEquals(429, e.status());
        assertEquals(Duration.ofSeconds(7), e.retryAfter());
        assertEquals("The provider answered HTTP 429.", e.getMessage());
    }
}
