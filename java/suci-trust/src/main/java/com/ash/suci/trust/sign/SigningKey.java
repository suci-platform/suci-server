// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.trust.sign;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * A composite signing key (F-TRU-01): ML-DSA-65 (FIPS 204, quantum-resistant) <b>and</b> Ed25519 (RFC 8032), both from the JDK. A
 * signature is valid only when both halves are: an Edition stays trustworthy if either algorithm falls, and the classical half keeps
 * today's verifiers able to check it. The key id is derived from both public keys, so a public key cannot be swapped under an id.
 *
 * <p>Signature encoding: {@code 0x01 | u16 ML-DSA length | ML-DSA signature | u16 Ed25519 length | Ed25519 signature}. The signed bytes are
 * prefixed with a domain label ({@code suci-edition/1}...), so a signature made for one purpose is never valid for another.
 */
public final class SigningKey {

    public static final String ALGORITHMS = "ML-DSA-65+Ed25519";
    private static final byte VERSION = 1;

    private final String keyId;
    private final KeyPair mlDsa;
    private final KeyPair ed25519;

    private SigningKey(KeyPair mlDsa, KeyPair ed25519) {
        this.mlDsa = mlDsa;
        this.ed25519 = ed25519;
        this.keyId = keyIdOf(mlDsa.getPublic().getEncoded(), ed25519.getPublic().getEncoded());
    }

    /** A new key pair of each kind. */
    public static SigningKey generate() {
        try {
            return new SigningKey(KeyPairGenerator.getInstance("ML-DSA-65").generateKeyPair(), KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        } catch (GeneralSecurityException e) {
            throw new SigningException("this Java has no ML-DSA-65 or Ed25519 (Java 24 or later is needed): " + e.getMessage(), e);
        }
    }

    /** {@code sk-} and 16 bytes of SHA-256 over both public keys, base64url. */
    public static String keyIdOf(byte[] mlDsaPublic, byte[] ed25519Public) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            d.update("suci-signing-key/1".getBytes(StandardCharsets.UTF_8));
            d.update(mlDsaPublic);
            d.update(ed25519Public);
            return "sk-" + Base64.getUrlEncoder().withoutPadding().encodeToString(java.util.Arrays.copyOf(d.digest(), 16));
        } catch (GeneralSecurityException e) {
            throw new SigningException("SHA-256: " + e.getMessage(), e);
        }
    }

    public String keyId() {
        return keyId;
    }

    public PublicKeys publicKeys() {
        return new PublicKeys(keyId, mlDsa.getPublic().getEncoded(), ed25519.getPublic().getEncoded());
    }

    /** Signs {@code data} for {@code purpose} with both algorithms. */
    public byte[] sign(String purpose, byte[] data) {
        try {
            byte[] message = labelled(purpose, data);
            byte[] a = sign("ML-DSA", mlDsa.getPrivate(), message);
            byte[] b = sign("Ed25519", ed25519.getPrivate(), message);
            ByteArrayOutputStream out = new ByteArrayOutputStream(a.length + b.length + 5);
            DataOutputStream d = new DataOutputStream(out);
            d.writeByte(VERSION);
            d.writeShort(a.length);
            d.write(a);
            d.writeShort(b.length);
            d.write(b);
            return out.toByteArray();
        } catch (GeneralSecurityException | IOException e) {
            throw new SigningException("signing failed: " + e.getMessage(), e);
        }
    }

    /** Whether {@code signature} is both halves of a signature by {@code keys} over {@code data} for {@code purpose}. Never throws on bad input. */
    public static boolean verify(PublicKeys keys, String purpose, byte[] data, byte[] signature) {
        if (keys == null || signature == null || !keys.keyId().equals(keyIdOf(keys.mlDsa(), keys.ed25519()))) {
            return false;
        }
        try {
            DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(signature));
            if (in.readByte() != VERSION) {
                return false;
            }
            byte[] a = in.readNBytes(in.readUnsignedShort());
            byte[] b = in.readNBytes(in.readUnsignedShort());
            if (in.read() != -1) {
                return false;
            }
            byte[] message = labelled(purpose, data);
            return check("ML-DSA", "ML-DSA", keys.mlDsa(), message, a) && check("Ed25519", "Ed25519", keys.ed25519(), message, b);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    /** The private and public keys, for the key file: never logged, never sent. */
    byte[] encoded() {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(out);
            for (byte[] part : new byte[][] {mlDsa.getPrivate().getEncoded(), mlDsa.getPublic().getEncoded(), ed25519.getPrivate().getEncoded(),
                    ed25519.getPublic().getEncoded()}) {
                d.writeInt(part.length);
                d.write(part);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new SigningException(e.getMessage(), e);
        }
    }

    static SigningKey decode(byte[] encoded) {
        try {
            DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(encoded));
            byte[][] p = new byte[4][];
            for (int i = 0; i < 4; i++) {
                int n = in.readInt();
                if (n < 0 || n > 65_536) {
                    throw new IOException("bad length");
                }
                p[i] = in.readNBytes(n);
            }
            KeyFactory ml = KeyFactory.getInstance("ML-DSA");
            KeyFactory ed = KeyFactory.getInstance("Ed25519");
            return new SigningKey(new KeyPair(ml.generatePublic(new X509EncodedKeySpec(p[1])), ml.generatePrivate(new PKCS8EncodedKeySpec(p[0]))),
                    new KeyPair(ed.generatePublic(new X509EncodedKeySpec(p[3])), ed.generatePrivate(new PKCS8EncodedKeySpec(p[2]))));
        } catch (IOException | GeneralSecurityException e) {
            throw new SigningException("not a Sūci signing key: " + e.getMessage(), e);
        }
    }

    private static byte[] labelled(String purpose, byte[] data) {
        byte[] label = (purpose + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] m = new byte[label.length + data.length];
        System.arraycopy(label, 0, m, 0, label.length);
        System.arraycopy(data, 0, m, label.length, data.length);
        return m;
    }

    private static byte[] sign(String alg, PrivateKey key, byte[] message) throws GeneralSecurityException {
        Signature s = Signature.getInstance(alg);
        s.initSign(key);
        s.update(message);
        return s.sign();
    }

    private static boolean check(String alg, String keyAlg, byte[] publicKey, byte[] message, byte[] sig) throws GeneralSecurityException {
        PublicKey k = KeyFactory.getInstance(keyAlg).generatePublic(new X509EncodedKeySpec(publicKey));
        Signature s = Signature.getInstance(alg);
        s.initVerify(k);
        s.update(message);
        return s.verify(sig);
    }

    @Override
    public String toString() {
        return "SigningKey[" + keyId + ", " + ALGORITHMS + ", ••••]";
    }

    /** What anyone needs to check a signature: published in the catalogue ({@code signing_keys}). */
    public record PublicKeys(String keyId, byte[] mlDsa, byte[] ed25519) {
    }
}
