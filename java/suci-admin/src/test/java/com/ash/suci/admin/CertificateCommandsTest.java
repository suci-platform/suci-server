// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.records.certificates.Certificate;
import com.ash.suci.records.certificates.CertificateBody;
import com.ash.suci.trust.sign.SigningKey;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * {@code suci-admin certificate verify} (S17 §5): a certificate verifies only against the signing key the operator trusts, never merely
 * against the public halves it carries; a changed body or another key is NOT VERIFIED (exit 1); a saved file is checked with no server.
 */
class CertificateCommandsTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final SigningKey BANK = SigningKey.generate(), FORGER = SigningKey.generate();

    static ObjectNode certificate(SigningKey signer, String bodyOverride) {
        Instant at = Instant.parse("2026-12-30T10:00:00Z");
        String body = CertificateBody.canonical(new Certificate(UUID.randomUUID(), UUID.randomUUID(),
                CallNumber.parse("cn=Market Risk Limits Policy,ou=Market Risk,ou=Risk,o=Bank"), 1, "k-AbCdEfGhIjKlMnOpQrStUv", at, "SCHEDULE",
                CertificateBody.schedule("RS-7Y", 1, "SEC 17a-4(b)(4)"), "cora", "cole", "kim", Map.of("chunks", 4L), at));
        byte[] signature = signer.sign(CertificateBody.PURPOSE, body.getBytes(StandardCharsets.UTF_8));
        SigningKey.PublicKeys pk = signer.publicKeys();
        return JSON.createObjectNode().put("certificateId", "c").put("edition", 1).put("callNumber", "cn=Market Risk Limits Policy")
                .put("body", bodyOverride == null ? body : bodyOverride).put("signature", Base64.getEncoder().encodeToString(signature))
                .put("signingKeyId", signer.keyId()).put("mlDsaPublic", Base64.getEncoder().encodeToString(pk.mlDsa()))
                .put("ed25519Public", Base64.getEncoder().encodeToString(pk.ed25519()));
    }

    @Test
    void onlyTheTrustedKeyVerifies() {
        ObjectNode good = certificate(BANK, null);
        assertNull(CertificateCommands.verdict(good, BANK.keyId()));
        ObjectNode forged = certificate(FORGER, null);
        assertTrue(CertificateCommands.verdict(forged, BANK.keyId()).startsWith("NOT VERIFIED: the certificate was signed by key " + FORGER.keyId()),
                "a forger's certificate carries the forger's halves: they are not the trusted key");
        String changed = good.path("body").asText().replace("\"kim\"", "\"kai\"");
        ObjectNode tampered = certificate(BANK, changed);
        assertEquals("NOT VERIFIED: the signature does not match the certificate's body", CertificateCommands.verdict(tampered, BANK.keyId()));
        assertTrue(CertificateCommands.verdict(JSON.createObjectNode(), BANK.keyId()).startsWith("the certificate is not well formed"));
    }

    @Test
    void aSavedCertificateIsCheckedWithoutTheServer() throws Exception {
        Path dir = Files.createDirectories(Path.of("target", "certificate-verify-" + UUID.randomUUID()));
        try {
            Path file = dir.resolve("certificate.json");
            Files.writeString(file, JSON.writeValueAsString(certificate(BANK, null)));
            ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
            int code = SuciAdmin.run(new String[] {"certificate", "verify", file.toString(), "--trusted-key", BANK.keyId(), "--server", "http://127.0.0.1:9"},
                    Map.of(), dir.resolve("none.properties"), new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
            assertEquals(0, code, err.toString(StandardCharsets.UTF_8));
            assertTrue(out.toString(StandardCharsets.UTF_8).startsWith("verified: certificate c"));
            code = SuciAdmin.run(new String[] {"certificate", "verify", file.toString(), "--trusted-key", FORGER.keyId(), "--server", "http://127.0.0.1:9"},
                    Map.of(), dir.resolve("none.properties"), new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
            assertEquals(1, code, "another key: NOT VERIFIED");
            assertTrue(err.toString(StandardCharsets.UTF_8).contains("NOT VERIFIED"));
            assertEquals(2, SuciAdmin.run(new String[] {"certificate", "verify", file.toString()}, Map.of(), dir.resolve("none.properties"),
                    new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8)), "the trusted key is required");
        } finally {
            try (var all = Files.walk(dir)) {
                for (Path p : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }
}
