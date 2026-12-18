// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

class TokensAndPasswordsTest {

    private static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
    private static final Instant NOW = Instant.parse("2026-12-18T10:00:00Z");

    @Test
    void aTokenRoundTrips() {
        String t = Tokens.mint("ana", List.of("Reader", "service"), NOW.plusSeconds(300), SECRET);
        Tokens.Claims c = Tokens.verify(t, SECRET, NOW).orElseThrow();
        assertEquals("ana", c.subject());
        assertEquals(List.of("Reader", "service"), c.roles());
        assertTrue(c.isService());
    }

    @Test
    void refusesExpiredForgedAndOtherAlgorithms() {
        String t = Tokens.mint("ana", List.of(), NOW.plusSeconds(300), SECRET);
        assertTrue(Tokens.verify(t, SECRET, NOW.plusSeconds(301)).isEmpty(), "expired");
        assertTrue(Tokens.verify(t, "another-secret-another-secret-xx".getBytes(StandardCharsets.UTF_8), NOW).isEmpty(), "wrong key");
        String[] p = t.split("\\.");
        String none = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
        assertTrue(Tokens.verify(none + "." + p[1] + ".", SECRET, NOW).isEmpty(), "alg none");
        String admin = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"sub\":\"root\",\"roles\":[\"Admin\"],\"exp\":9999999999}".getBytes(StandardCharsets.UTF_8));
        assertTrue(Tokens.verify(p[0] + "." + admin + "." + p[2], SECRET, NOW).isEmpty(), "claims swapped");
        assertTrue(Tokens.verify("garbage", SECRET, NOW).isEmpty());
    }

    @Test
    void passwordsHashAndCheck() {
        String h = Passwords.hash("correct horse battery");
        assertTrue(h.startsWith("pbkdf2-sha256$600000$"));
        assertTrue(Passwords.matches("correct horse battery", h));
        assertFalse(Passwords.matches("correct horse batterz", h));
        assertFalse(Passwords.matches("x", "not-a-hash"));
        assertThrows(IdentityException.class, () -> Passwords.hash("short"));
    }
}
