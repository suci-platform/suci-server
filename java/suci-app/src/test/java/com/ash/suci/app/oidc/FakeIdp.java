// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.oidc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A small OpenID Connect provider for tests: discovery, signing keys (rotatable), and a token endpoint that checks PKCE as a real one does. */
public final class FakeIdp implements AutoCloseable {

    public static final String CLIENT = "suci-test-client";
    static final ObjectMapper JSON = new ObjectMapper();

    private final HttpServer http;
    public final String issuer;
    private final List<Map.Entry<String, KeyPair>> keys = new ArrayList<>();
    private final Map<String, Map<String, Object>> codes = new ConcurrentHashMap<>();   // code -> claims (+ the expected challenge)
    public volatile String lastVerifier;

    public FakeIdp() throws Exception {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + http.getAddress().getPort() + "/tenant";
        rotate();
        http.createContext("/tenant/.well-known/openid-configuration", x -> send(x, Map.of("issuer", issuer, "authorization_endpoint", issuer + "/authorize",
                "token_endpoint", issuer + "/token", "jwks_uri", issuer + "/keys")));
        http.createContext("/tenant/keys", x -> {
            List<Map<String, String>> out = new ArrayList<>();
            for (var k : keys) {
                RSAPublicKey pub = (RSAPublicKey) k.getValue().getPublic();
                out.add(Map.of("kty", "RSA", "use", "sig", "kid", k.getKey(), "n", b64(unsigned(pub.getModulus().toByteArray())),
                        "e", b64(unsigned(pub.getPublicExponent().toByteArray()))));
            }
            send(x, Map.of("keys", out));
        });
        http.createContext("/tenant/token", this::token);
        http.start();
    }

    /** A new signing key; the old ones stay published (as providers do during rotation). */
    public synchronized String rotate() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        String kid = "k" + (keys.size() + 1);
        keys.add(Map.entry(kid, g.generateKeyPair()));
        return kid;
    }

    /** The provider "signs the person in": the code it will accept once, for the sign-in that sent them (its authorize URL). */
    public String approve(String authorizeUrl, Map<String, Object> claims) {
        Map<String, String> q = query(URI.create(authorizeUrl).getRawQuery());
        Map<String, Object> c = new LinkedHashMap<>(claims);
        c.putIfAbsent("iss", issuer);
        c.putIfAbsent("aud", q.get("client_id"));
        c.putIfAbsent("nonce", q.get("nonce"));
        c.putIfAbsent("iat", Instant.now().getEpochSecond());
        c.putIfAbsent("exp", Instant.now().plusSeconds(300).getEpochSecond());
        c.put("_challenge", q.get("code_challenge"));
        String code = "code-" + codes.size() + "-" + System.nanoTime();
        codes.put(code, c);
        return code;
    }

    /** An ID token signed with the newest key (or a given one), for tests of the checks themselves. */
    public String sign(Map<String, Object> claims, String alg, String kid) throws Exception {
        KeyPair kp = keys.stream().filter(k -> k.getKey().equals(kid)).findFirst().orElse(keys.getLast()).getValue();
        String head = b64(JSON.writeValueAsBytes(Map.of("alg", alg, "kid", kid, "typ", "JWT")));
        String body = b64(JSON.writeValueAsBytes(claims));
        Signature s = Signature.getInstance(Map.of("RS256", "SHA256withRSA", "RS384", "SHA384withRSA", "RS512", "SHA512withRSA").getOrDefault(alg, "SHA256withRSA"));
        s.initSign(kp.getPrivate());
        s.update((head + "." + body).getBytes(StandardCharsets.US_ASCII));
        return head + "." + body + "." + b64(s.sign());
    }

    public String newestKid() {
        return keys.getLast().getKey();
    }

    private void token(HttpExchange x) throws IOException {
        Map<String, String> f = query(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        Map<String, Object> c = codes.remove(f.getOrDefault("code", ""));
        lastVerifier = f.get("code_verifier");
        if (c == null || !CLIENT.equals(f.get("client_id")) || !"authorization_code".equals(f.get("grant_type"))
                || !OidcClient.challenge(f.getOrDefault("code_verifier", "")).equals(c.remove("_challenge"))) {
            x.sendResponseHeaders(400, -1);
            x.close();
            return;
        }
        try {
            send(x, Map.of("token_type", "Bearer", "id_token", sign(c, "RS256", newestKid()), "access_token", "unused"));
        } catch (Exception e) {
            x.sendResponseHeaders(500, -1);
            x.close();
        }
    }

    static Map<String, String> query(String q) {
        Map<String, String> out = new HashMap<>();
        if (q != null) {
            for (String kv : q.split("&")) {
                String[] p = kv.split("=", 2);
                out.put(URLDecoder.decode(p[0], StandardCharsets.UTF_8), p.length > 1 ? URLDecoder.decode(p[1], StandardCharsets.UTF_8) : "");
            }
        }
        return out;
    }

    private static void send(HttpExchange x, Object body) throws IOException {
        byte[] b = JSON.writeValueAsBytes(body);
        x.getResponseHeaders().add("Content-Type", "application/json");
        x.sendResponseHeaders(200, b.length);
        x.getResponseBody().write(b);
        x.close();
    }

    private static byte[] unsigned(byte[] b) {
        return b.length > 1 && b[0] == 0 ? java.util.Arrays.copyOfRange(b, 1, b.length) : b;
    }

    static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    @Override
    public void close() {
        http.stop(0);
    }
}
