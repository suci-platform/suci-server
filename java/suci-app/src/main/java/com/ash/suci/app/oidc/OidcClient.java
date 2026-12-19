// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.oidc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * The server's side of OpenID Connect (authorization code flow with PKCE): the provider's discovery document and signing keys, the
 * redirect address, the code exchange and the ID token check. Uses only the JDK. The ID token must be signed RS256, RS384 or RS512 by a
 * key the provider publishes, name this installation as its audience and the configured issuer as its issuer, be current, and carry the
 * nonce this server made for this sign-in.
 */
public final class OidcClient {

    /** Refused sign-in: the words are safe to show and to log. */
    public static final class OidcException extends RuntimeException {
        public OidcException(String message) {
            super(message);
        }
    }

    private static final Duration SKEW = Duration.ofSeconds(60);
    private static final Map<String, String> ALGS = Map.of("RS256", "SHA256withRSA", "RS384", "SHA384withRSA", "RS512", "SHA512withRSA");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final OidcSettings s;
    private final HttpClient http;
    private volatile JsonNode discovery;
    private volatile Instant discoveredAt = Instant.EPOCH;
    private final Map<String, PublicKey> keys = new ConcurrentHashMap<>();
    private volatile Instant keysAt = Instant.EPOCH;

    public OidcClient(OidcSettings settings) {
        this.s = settings;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public static String random() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public static String challenge(String verifier) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Where to send the person: the provider's sign-in page, for this state, nonce and PKCE verifier. */
    public String authorizeUrl(String state, String nonce, String verifier) {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("response_type", "code");
        q.put("client_id", s.clientId());
        q.put("redirect_uri", s.redirectUri());
        q.put("scope", s.scopes());
        q.put("state", state);
        q.put("nonce", nonce);
        q.put("code_challenge", challenge(verifier));
        q.put("code_challenge_method", "S256");
        q.put("response_mode", "query");
        return text(discovery(), "authorization_endpoint") + "?" + form(q);
    }

    /** Exchanges the code and returns the ID token's claims once checked. */
    public JsonNode finish(String code, String verifier, String nonce) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("grant_type", "authorization_code");
        f.put("code", code);
        f.put("redirect_uri", s.redirectUri());
        f.put("client_id", s.clientId());
        f.put("code_verifier", verifier);
        if (!s.clientSecret().isBlank()) {
            f.put("client_secret", s.clientSecret());
        }
        JsonNode answer = call(HttpRequest.newBuilder(URI.create(text(discovery(), "token_endpoint"))).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form(f))).build(), "the provider did not accept the sign-in code");
        if (!answer.hasNonNull("id_token")) {
            throw new OidcException("the provider sent no ID token");
        }
        return verify(answer.get("id_token").asText(), nonce, Instant.now());
    }

    JsonNode verify(String idToken, String nonce, Instant now) {
        String[] part = idToken.split("\\.");
        if (part.length != 3) {
            throw new OidcException("the ID token is malformed");
        }
        JsonNode head = parse(part[0]), claims = parse(part[1]);
        String alg = head.path("alg").asText(), kid = head.path("kid").asText("");
        if (!ALGS.containsKey(alg)) {
            throw new OidcException("the ID token is signed with " + alg + ", which Sūci does not accept");
        }
        try {
            Signature sig = Signature.getInstance(ALGS.get(alg));
            sig.initVerify(key(kid));
            sig.update((part[0] + "." + part[1]).getBytes(StandardCharsets.US_ASCII));
            if (!sig.verify(Base64.getUrlDecoder().decode(part[2]))) {
                throw new OidcException("the ID token's signature is wrong");
            }
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            throw new OidcException("the ID token's signature could not be checked");
        }
        if (!text(discovery(), "issuer").equals(claims.path("iss").asText())) {
            throw new OidcException("the ID token comes from another issuer");
        }
        JsonNode aud = claims.path("aud");
        boolean ours = aud.isArray() ? java.util.stream.StreamSupport.stream(aud.spliterator(), false).anyMatch(a -> s.clientId().equals(a.asText()))
                : s.clientId().equals(aud.asText());
        if (!ours || aud.isArray() && aud.size() > 1 && !s.clientId().equals(claims.path("azp").asText())) {
            throw new OidcException("the ID token is meant for another application");
        }
        if (!claims.has("exp") || Instant.ofEpochSecond(claims.get("exp").asLong()).plus(SKEW).isBefore(now)) {
            throw new OidcException("the ID token has expired");
        }
        if (claims.has("iat") && Instant.ofEpochSecond(claims.get("iat").asLong()).minus(SKEW).isAfter(now)) {
            throw new OidcException("the ID token is dated in the future");
        }
        if (!java.security.MessageDigest.isEqual(nonce.getBytes(StandardCharsets.UTF_8), claims.path("nonce").asText().getBytes(StandardCharsets.UTF_8))) {
            throw new OidcException("the ID token belongs to another sign-in");
        }
        if (s.requireMfa() && !java.util.stream.StreamSupport.stream(claims.path("amr").spliterator(), false).anyMatch(a -> "mfa".equals(a.asText()))) {
            throw new OidcException("this installation needs multi-factor sign-in, and the provider did not report it (amr)");
        }
        return claims;
    }

    private PublicKey key(String kid) throws java.security.GeneralSecurityException {
        PublicKey k = keys.get(kid);
        if (k == null && Duration.between(keysAt, Instant.now()).toSeconds() >= 60) {   // a rotated key: fetch the set again, at most once a minute
            loadKeys();
            k = keys.get(kid);
        }
        if (k == null && kid.isEmpty() && keys.size() == 1) {
            k = keys.values().iterator().next();
        }
        if (k == null) {
            throw new OidcException("the ID token is signed with a key the provider does not publish");
        }
        return k;
    }

    private synchronized void loadKeys() throws java.security.GeneralSecurityException {
        JsonNode set = call(HttpRequest.newBuilder(URI.create(text(discovery(), "jwks_uri"))).timeout(Duration.ofSeconds(10)).GET().build(),
                "the provider's signing keys could not be read");
        KeyFactory rsa = KeyFactory.getInstance("RSA");
        for (JsonNode j : set.path("keys")) {
            if ("RSA".equals(j.path("kty").asText()) && !"enc".equals(j.path("use").asText())) {
                BigInteger n = new BigInteger(1, Base64.getUrlDecoder().decode(j.path("n").asText()));
                BigInteger e = new BigInteger(1, Base64.getUrlDecoder().decode(j.path("e").asText()));
                keys.put(j.path("kid").asText(""), rsa.generatePublic(new RSAPublicKeySpec(n, e)));
            }
        }
        keysAt = Instant.now();
    }

    private JsonNode discovery() {
        if (discovery == null || Duration.between(discoveredAt, Instant.now()).toHours() >= 1) {
            JsonNode d = call(HttpRequest.newBuilder(URI.create(s.issuer() + "/.well-known/openid-configuration")).timeout(Duration.ofSeconds(10)).GET().build(),
                    "the provider's discovery document could not be read");
            if (!s.issuer().equals(d.path("issuer").asText().replaceAll("/$", ""))) {
                throw new OidcException("the provider names another issuer than " + s.issuer());
            }
            discovery = d;
            discoveredAt = Instant.now();
        }
        return discovery;
    }

    private JsonNode call(HttpRequest req, String failure) {
        try {
            HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 != 2) {
                throw new OidcException(failure + " (HTTP " + r.statusCode() + ")");
            }
            return JSON.readTree(r.body());
        } catch (java.io.IOException e) {
            throw new OidcException(failure + " (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OidcException(failure + " (interrupted)");
        }
    }

    private static JsonNode parse(String b64) {
        try {
            return JSON.readTree(Base64.getUrlDecoder().decode(b64));
        } catch (java.io.IOException | IllegalArgumentException e) {
            throw new OidcException("the ID token is malformed");
        }
    }

    private static String text(JsonNode n, String field) {
        if (!n.hasNonNull(field)) {
            throw new OidcException("the provider's discovery document has no " + field);
        }
        return n.get(field).asText();
    }

    private static String form(Map<String, String> m) {
        return m.entrySet().stream().map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}
