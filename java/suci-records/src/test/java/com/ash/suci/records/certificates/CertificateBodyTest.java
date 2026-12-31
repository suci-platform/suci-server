// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.certificates;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The certificate of destruction's body (S17 §5, review L5): canonical (sorted keys, the same bytes every time), what it certifies and who sat
 * in the three seats, and never a title, a content hash or anything that could be one. A kind of removed thing named like content is refused.
 */
class CertificateBodyTest {

    static final UUID ID = UUID.fromString("0b6f6c1e-2a39-4d61-9d0c-7f3c1b0e4a11"), CARD = UUID.fromString("5d1f4c2a-7e3b-4a8c-b1d2-3e4f5a6b7c8d");
    static final CallNumber LIMITS = CallNumber.parse("cn=Market Risk Limits Policy,ou=Market Risk,ou=Risk,o=Bank");
    static final Instant AT = Instant.parse("2026-12-30T10:00:00.123456Z");

    static Certificate cert(Map<String, Long> removed, Map<String, String> detail, String keyId) {
        return new Certificate(ID, CARD, LIMITS, 3, keyId, AT, "SCHEDULE", detail, "cora", "cole", "kim", removed, AT);
    }

    @Test
    void theBodyIsCanonicalAndCarriesNoTitleOrHash() {
        String body = CertificateBody.canonical(cert(Map.of("facts", 2L, "chunks", 7L), CertificateBody.schedule("RS-7Y", 2, "SEC 17a-4(b)(4)"), "k-AbCdEfGhIjKlMnOpQrStUv"));
        assertEquals(body, CertificateBody.canonical(cert(Map.of("chunks", 7L, "facts", 2L), CertificateBody.schedule("RS-7Y", 2, "SEC 17a-4(b)(4)"),
                "k-AbCdEfGhIjKlMnOpQrStUv")), "the same bytes whatever the order given");
        assertTrue(body.startsWith("{\"approvedBy\":\"cole\",\"at\":\"2026-12-30T10:00:00.123456Z\",\"basis\":\"SCHEDULE\",\"callNumber\":"), body);
        assertTrue(body.contains("\"removed\":{\"chunks\":7,\"facts\":2}"));
        assertTrue(body.contains("\"schedule\":{\"citation\":\"SEC 17a-4(b)(4)\",\"code\":\"RS-7Y\",\"version\":2}"), "a version is a number");
        assertTrue(body.contains("\"edition\":3,"));
        assertTrue(body.contains("\"limits\":"), "what it does not certify");
        assertFalse(body.contains("title") || body.contains("sha") || body.contains("hash"));
    }

    @Test
    void whatCouldCarryContentIsRefused() {
        for (String kind : Map.of("titles", 1, "passageCount", 1, "contentRows", 1, "sha256", 1, "Chunks", 1, "body", 1).keySet()) {
            assertThrows(IllegalArgumentException.class, () -> CertificateBody.canonical(cert(Map.of(kind, 1L), CertificateBody.schedule("RS-7Y", 1, "c"), null)),
                    kind);
        }
        assertThrows(IllegalArgumentException.class, () -> CertificateBody.canonical(cert(Map.of("chunks", -1L), CertificateBody.schedule("RS-7Y", 1, "c"), null)));
        assertThrows(IllegalArgumentException.class, () -> CertificateBody.canonical(cert(Map.of(), CertificateBody.schedule("RS-7Y", 1, "a".repeat(32)
                .replace('a', 'f')), null)), "a citation that could be a hash");
        assertThrows(IllegalArgumentException.class, () -> CertificateBody.canonical(cert(Map.of(), Map.of("code", "RS-7Y", "title", "Limits"), null)),
                "a schedule names its code, version and citation only");
        assertThrows(IllegalArgumentException.class, () -> new Certificate(ID, CARD, LIMITS, 1, null, AT, "WHIM", Map.of(), "a", "b", "c", Map.of(), AT));
    }

    @Test
    void anErasureNamesItsRequestAndBasis() {
        String body = CertificateBody.canonical(new Certificate(ID, CARD, LIMITS, 1, null, null, "ERASURE", CertificateBody.erasure(ID.toString(), "DSAR"),
                "privacy", "cole", "kim", Map.of(), AT));
        assertTrue(body.contains("\"erasure\":{\"basis\":\"DSAR\",\"requestId\":\"" + ID + "\"}"), body);
        assertFalse(body.contains("keyId") || body.contains("keyWipedAt") || body.contains("schedule"));
    }

    /** B1: a long Volume name and a pairwise OIDC subject are names, not hashes; the rule still holds for every other string. */
    @Test
    void longNamesAreNotHashes() {
        CallNumber icaap = CallNumber.parse("cn=ICAAP_2026_Internal_Capital_Adequacy_Assessment,ou=Risk,o=Bank");
        String subject = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-AbCdEfGh";
        String body = CertificateBody.canonical(new Certificate(ID, CARD, icaap, 1, null, AT, "SCHEDULE", CertificateBody.schedule("RS-7Y", 1, "c"), subject,
                "cole", "f".repeat(64), Map.of(), AT));
        assertTrue(body.contains(subject) && body.contains("ICAAP_2026"));
        assertTrue(CertificateBody.hashLike(subject), "elsewhere it would be refused");
    }
}
