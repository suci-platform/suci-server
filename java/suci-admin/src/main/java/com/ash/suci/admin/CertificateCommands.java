// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.admin;

import com.ash.suci.records.certificates.PgCertificates;
import com.ash.suci.trust.sign.SigningKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

/**
 * {@code suci-admin certificate verify ID|FILE --trusted-key KEY_ID} (S17 §5, ruling 8 of the records review): checks a certificate of
 * destruction. The certificate arrives with the public halves of the key that signed it, so those halves prove nothing by themselves: the
 * operator names the signing key they trust (from {@code signing_keys}, or a record kept apart), and the halves must hash to that id before
 * the signature is checked. FILE is the JSON of {@code GET /api/v1/certificates/{id}} saved earlier, checked without the server.
 */
final class CertificateCommands {

    static final String USAGE = """
              certificate verify ID|FILE --trusted-key KEY_ID
                                                              check a certificate of destruction against the signing key you trust;
                                                              FILE: the saved JSON of the certificate, checked offline
            """;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final SuciAdmin admin;

    CertificateCommands(SuciAdmin admin) {
        this.admin = admin;
    }

    void run(SuciAdmin.Args a) throws IOException, InterruptedException {
        String sub = a.required("a certificate command (verify)");
        if (!sub.equals("verify")) {
            throw new SuciAdmin.Misuse("there is no certificate command '" + sub + "'; certificate verify ID|FILE --trusted-key KEY_ID");
        }
        String what = a.required("the certificate's id or a saved certificate file");
        String trusted = a.requiredOption("trusted-key");
        Path file = Path.of(what);
        JsonNode cert = Files.isRegularFile(file) ? JSON.readTree(Files.readString(file, StandardCharsets.UTF_8))
                : admin.call("GET", "/api/v1/certificates/" + SuciAdmin.seg(what), null);
        String verdict = verdict(cert, trusted);
        if (verdict != null) {
            throw new SuciAdmin.Refused(verdict);
        }
        admin.show(cert, () -> admin.out.println("verified: certificate " + cert.path("certificateId").asText() + " for Edition " + cert.path("edition").asText()
                + " of " + cert.path("callNumber").asText() + ", signed by " + trusted + "."));
    }

    /** Null when the certificate is signed by the trusted key over its body; otherwise the one sentence why not. */
    static String verdict(JsonNode cert, String trusted) {
        byte[] body, signature, ml, ed;
        try {
            body = cert.path("body").asText("").getBytes(StandardCharsets.UTF_8);
            signature = Base64.getDecoder().decode(cert.path("signature").asText(""));
            ml = Base64.getDecoder().decode(cert.path("mlDsaPublic").asText(""));
            ed = Base64.getDecoder().decode(cert.path("ed25519Public").asText(""));
        } catch (IllegalArgumentException e) {
            return "the certificate is not well formed: its signature or key is not base64";
        }
        if (body.length == 0 || signature.length == 0 || ml.length == 0 || ed.length == 0) {
            return "the certificate is not well formed: it lacks its body, signature or key";
        }
        String keyId;
        try {
            keyId = SigningKey.keyIdOf(ml, ed);
        } catch (RuntimeException e) {
            return "the certificate's key is not a signing key";
        }
        if (!keyId.equals(trusted.strip())) {
            return "NOT VERIFIED: the certificate was signed by key " + keyId + ", not the trusted key " + trusted.strip();
        }
        if (!PgCertificates.check(body, signature, ml, ed)) {
            return "NOT VERIFIED: the signature does not match the certificate's body";
        }
        return null;
    }
}
