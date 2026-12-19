// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The ID token checks, each one, against a provider that really signs. */
class OidcClientTest {

    static FakeIdp idp;
    static OidcClient client;

    @BeforeAll
    static void up() throws Exception {
        idp = new FakeIdp();
        client = new OidcClient(settings(true));
    }

    @AfterAll
    static void down() {
        idp.close();
    }

    static OidcSettings settings(boolean mfa) {
        return new OidcSettings(true, "Test IdP", idp.issuer, FakeIdp.CLIENT, "", "http://localhost:19480/login/oidc/callback", "openid profile",
                "oid", "preferred_username", "name", "groups", mfa, false, Duration.ofMinutes(10));
    }

    static Map<String, Object> claims(String nonce) {
        Map<String, Object> c = new HashMap<>(Map.of("iss", idp.issuer, "aud", FakeIdp.CLIENT, "oid", "0001", "nonce", nonce,
                "iat", Instant.now().getEpochSecond(), "exp", Instant.now().plusSeconds(300).getEpochSecond(), "amr", List.of("pwd", "mfa")));
        return c;
    }

    String token(Map<String, Object> c) throws Exception {
        return idp.sign(c, "RS256", idp.newestKid());
    }

    @Test
    void aGoodTokenPasses() throws Exception {
        assertEquals("0001", client.verify(token(claims("n1")), "n1", Instant.now()).get("oid").asText());
    }

    @Test
    void everyCheckRefuses() throws Exception {
        record Case(String why, Map<String, Object> change, String nonce) {
        }
        for (Case k : List.of(new Case("another sign-in", Map.of(), "n2"), new Case("another issuer", Map.of("iss", "https://evil.example"), "n1"),
                new Case("another application", Map.of("aud", "someone-else"), "n1"),
                new Case("expired", Map.of("exp", Instant.now().minusSeconds(600).getEpochSecond()), "n1"),
                new Case("from the future", Map.of("iat", Instant.now().plusSeconds(600).getEpochSecond()), "n1"),
                new Case("no mfa", Map.of("amr", List.of("pwd")), "n1"))) {
            Map<String, Object> c = claims("n1");
            c.putAll(k.change());
            assertThrows(OidcClient.OidcException.class, () -> client.verify(token(c), k.nonce(), Instant.now()), k.why());
        }
        String good = token(claims("n1"));
        String[] p = good.split("\\.");
        String forged = p[0] + "." + FakeIdp.b64(FakeIdp.JSON.writeValueAsBytes(Map.of("oid", "0002", "nonce", "n1"))) + "." + p[2];
        assertThrows(OidcClient.OidcException.class, () -> client.verify(forged, "n1", Instant.now()), "the claims were changed");
        assertThrows(OidcClient.OidcException.class, () -> client.verify(idp.sign(claims("n1"), "HS256", idp.newestKid()), "n1", Instant.now()), "HS256 refused");
        String none = FakeIdp.b64("{\"alg\":\"none\"}".getBytes()) + "." + p[1] + ".";
        assertThrows(OidcClient.OidcException.class, () -> client.verify(none, "n1", Instant.now()), "alg none refused");
    }

    @Test
    void mfaIsOptionalOnlyWhenTheInstallationSaysSo() throws Exception {
        Map<String, Object> c = claims("n1");
        c.put("amr", List.of("pwd"));
        assertTrue(new OidcClient(settings(false)).verify(token(c), "n1", Instant.now()).has("oid"));
    }

    @Test
    void aRotatedKeyIsFetched() throws Exception {
        OidcClient fresh = new OidcClient(settings(true));
        fresh.verify(token(claims("n1")), "n1", Instant.now());                  // keys loaded
        String kid = idp.rotate();
        assertEquals(kid, idp.newestKid());
        assertThrows(OidcClient.OidcException.class, () -> fresh.verify(token(claims("n1")), "n1", Instant.now()),
                "not again within a minute (a forged kid cannot make the server hammer the provider)");
        assertTrue(new OidcClient(settings(true)).verify(token(claims("n1")), "n1", Instant.now()).has("oid"), "a new client sees the new key");
    }

    @Test
    void theAuthorizeAddressCarriesPkceAndTheNonce() {
        String url = client.authorizeUrl("st", "no", "verifier-123");
        Map<String, String> q = FakeIdp.query(java.net.URI.create(url).getRawQuery());
        assertEquals("S256", q.get("code_challenge_method"));
        assertEquals(OidcClient.challenge("verifier-123"), q.get("code_challenge"));
        assertEquals("no", q.get("nonce"));
        assertTrue(url.startsWith(idp.issuer + "/authorize?"));
    }
}
