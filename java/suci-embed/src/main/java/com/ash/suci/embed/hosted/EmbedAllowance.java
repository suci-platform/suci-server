// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed.hosted;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * The owner's signed allowance for an {@code external} hosted embedder (S15 §2), as {@code ExternalAllowance} is for language models but under
 * its own settings: under the production profile a hosted model of residency {@code external} embeds nothing unless
 * {@code suci.search.embed.allow-external} is true and {@code suci.search.embed.allow-external-signature} holds the owner's Ed25519 signature
 * (base64) over {@link #statement}, checked with the public key in {@code suci.search.embed.owner-public-key-file} (X.509, PEM or base64).
 *
 * <p>The statement names the exact host, residency and identity hash, so moving to another host or another model needs a new signature. During a
 * switch two hosted models may be in reach: the signature setting may hold several signatures, separated by commas, and one that verifies is
 * enough.
 */
public final class EmbedAllowance {

    private EmbedAllowance() {
    }

    /** What the owner signs for one hosted model at one host. */
    public static String statement(String host, String residency, String identitySha256) {
        return "suci-embed/allow-external/1\n" + host + ' ' + residency + ' ' + identitySha256 + '\n';
    }

    /**
     * Null when the allowance covers this model at this host; otherwise why not, in one sentence.
     *
     * @param signatures base64 signatures, comma separated, or null
     * @param publicKey  the owner's public key file, or null
     */
    public static String refusal(boolean allowed, String signatures, Path publicKey, String host, String residency, String identitySha256) {
        String which = "The external embedding model " + identitySha256.substring(0, 12) + " at " + host;
        if (!allowed) {
            return which + " is refused in production unless suci.search.embed.allow-external is true and signed by the owner.";
        }
        if (signatures == null || signatures.isBlank() || publicKey == null) {
            return which + " needs the owner's signature (suci.search.embed.allow-external-signature) and public key (owner-public-key-file).";
        }
        PublicKey key;
        try {
            key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(pem(Files.readString(publicKey, StandardCharsets.US_ASCII))));
        } catch (IOException e) {
            return "The owner's public key file for embedding cannot be read.";
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return "The owner's public key file for embedding is not an Ed25519 public key.";
        }
        byte[] signed = statement(host, residency, identitySha256).getBytes(StandardCharsets.UTF_8);
        for (String s : signatures.split(",")) {
            try {
                Signature v = Signature.getInstance("Ed25519");
                v.initVerify(key);
                v.update(signed);
                if (v.verify(Base64.getDecoder().decode(s.strip()))) {
                    return null;
                }
            } catch (GeneralSecurityException | IllegalArgumentException e) {
                // not this one: the next
            }
        }
        return "The owner's signature does not cover the" + which.substring(3) + " as configured.";
    }

    private static byte[] pem(String text) {
        return Base64.getDecoder().decode(text.replaceAll("-----(BEGIN|END) PUBLIC KEY-----", "").replaceAll("\\s", ""));
    }
}
