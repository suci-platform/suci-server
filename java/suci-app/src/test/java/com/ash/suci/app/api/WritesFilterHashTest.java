// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * What an Idempotency-Key is matched on (leakage v11 ruling 5, privacy L9p): a DSAR case's names are never hashed into the key's row; every
 * other write still is matched on its body.
 */
class WritesFilterHashTest {

    static WritesFilter.Buffered request(String method, String path, String body) throws Exception {
        MockHttpServletRequest r = new MockHttpServletRequest(method, path);
        r.setContentType("application/json");
        r.setContent(body.getBytes(StandardCharsets.UTF_8));
        return WritesFilter.Buffered.of(r, 1 << 20);
    }

    static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void aDsarCaseIsMatchedOnItsPathAlone() throws Exception {
        String zelda = "{\"names\":[\"Zelda Quorn\"],\"identifiers\":[\"ZQ-778812\"]}";
        String other = "{\"names\":[\"Someone Else\"]}";
        String a = WritesFilter.hash(request("POST", "/api/v1/dsar/cases", zelda));
        assertEquals(a, WritesFilter.hash(request("POST", "/api/v1/dsar/cases", other)), "a retry with other names under the same key is the same request");
        assertNotEquals(sha256(zelda), a, "the kept hash is not the body's");
    }

    @Test
    void everyOtherWriteIsMatchedOnItsBody() throws Exception {
        assertNotEquals(WritesFilter.hash(request("POST", "/api/v1/erasures", "{\"basis\":\"ORDER\"}")),
                WritesFilter.hash(request("POST", "/api/v1/erasures", "{\"basis\":\"DSAR\"}")));
        assertNotEquals(WritesFilter.hash(request("POST", "/api/v1/dsar/cases/x/close", "{\"a\":1}")),
                WritesFilter.hash(request("POST", "/api/v1/dsar/cases/x/close", "{\"a\":2}")), "only the case's own proposal leaves out its body");
        assertNotEquals(WritesFilter.hash(request("PUT", "/api/v1/dsar/cases", "{\"a\":1}")),
                WritesFilter.hash(request("PUT", "/api/v1/dsar/cases", "{\"a\":2}")), "and only its POST");
    }
}
