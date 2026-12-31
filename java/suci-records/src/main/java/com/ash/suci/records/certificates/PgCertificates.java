// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.certificates;

import static com.ash.suci.records.store.RecordsStore.holdsAny;
import static com.ash.suci.records.store.RecordsStore.rows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.store.Digest;
import com.ash.suci.records.store.RecordsStore;
import com.ash.suci.trust.sign.SigningKey;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Certificates of destruction in PostgreSQL (S17 §5): issued on the destroying transaction's connection, after the Edition's key is destroyed
 * and before the item or erased Edition is marked DESTROYED, signed as Editions are (ML-DSA-65 + Ed25519, purpose
 * {@value CertificateBody#PURPOSE}) over the canonical body. Append-only. Read with retention.manage or audit.read; anyone else gets nothing
 * (the 404 of a missing certificate at the door). Keeps only final configuration.
 */
public final class PgCertificates implements Certificates {

    public static final String NO_CERTIFICATE = "There is no such certificate.";

    private final RecordsStore store;
    private final SigningKey signer;

    public PgCertificates(RecordsStore store, SigningKey signer) {
        this.store = store;
        this.signer = signer;
    }

    @Override
    public UUID issue(Connection c, Certificate certificate) throws SQLException {
        String body;
        try {
            body = CertificateBody.canonical(certificate);
        } catch (IllegalArgumentException e) {
            throw new SQLException("suci: " + e.getMessage(), "23514", e);
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        byte[] signature = signer.sign(CertificateBody.PURPOSE, bytes);
        RecordsStore.exec(c, "INSERT INTO destruction_certificates (certificate_id, card_id, body, body_sha256, signature, signing_key_id, at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                certificate.id(), certificate.cardId(), body, Digest.sha256(bytes), signature, signer.keyId(), RecordsStore.ts(certificate.at()));
        return certificate.id();
    }

    @Override
    public Optional<Certificate> read(UUID id, String actor) {
        return store.read(c -> {
            if (!reader(c, actor)) {
                return Optional.<Certificate>empty();
            }
            return load(c, id);
        });
    }

    @Override
    public Optional<byte[]> body(UUID id, String actor) {
        return signed(id, actor).map(Signed::body);
    }

    /** A certificate as stored, with what anyone needs to check it offline: its body, signature and the signing key's public halves. */
    public record Signed(UUID id, byte[] body, byte[] signature, String signingKeyId, byte[] mlDsaPublic, byte[] ed25519Public) {
    }

    /** {@link Signed} for retention.manage or audit.read; empty for anyone else, word for word as for a missing one. */
    public Optional<Signed> signed(UUID id, String actor) {
        return store.read(c -> {
            if (!reader(c, actor)) {
                return Optional.<Signed>empty();
            }
            List<Signed> s = rows(c, "SELECT d.body, d.signature, d.signing_key_id, k.ml_dsa_public, k.ed25519_public FROM destruction_certificates d "
                    + "JOIN signing_keys k ON k.key_id = d.signing_key_id WHERE d.certificate_id = ?", rs -> new Signed(id, rs.getString(1).getBytes(StandardCharsets.UTF_8),
                    rs.getBytes(2), rs.getString(3), rs.getBytes(4), rs.getBytes(5)), id);
            return s.isEmpty() ? Optional.<Signed>empty() : Optional.of(s.getFirst());
        });
    }

    @Override
    public boolean verify(byte[] body, byte[] signature, byte[] mlDsaPublic, byte[] ed25519Public) {
        return check(body, signature, mlDsaPublic, ed25519Public);
    }

    /** {@link #verify}, without a store: what {@code suci-admin certificate verify} runs offline. */
    public static boolean check(byte[] body, byte[] signature, byte[] mlDsaPublic, byte[] ed25519Public) {
        if (body == null || signature == null || mlDsaPublic == null || ed25519Public == null) {
            return false;
        }
        SigningKey.PublicKeys keys = new SigningKey.PublicKeys(SigningKey.keyIdOf(mlDsaPublic, ed25519Public), mlDsaPublic, ed25519Public);
        return SigningKey.verify(keys, CertificateBody.PURPOSE, body, signature);
    }

    private static boolean reader(Connection c, String actor) throws SQLException {
        return holdsAny(c, actor, RecordsVocabulary.RETENTION_MANAGE, RecordsVocabulary.AUDIT_READ);
    }

    private static Optional<Certificate> load(Connection c, UUID id) throws SQLException {
        record Head(UUID card, String callNumber, int edition, String keyId, java.time.Instant wiped, String basis, String decided, String approved,
                String destroyed, java.time.Instant at) {
        }
        List<Head> heads = rows(c, "SELECT d.card_id, b ->> 'callNumber', (b ->> 'edition')::int, b ->> 'keyId', (b ->> 'keyWipedAt')::timestamptz, b ->> 'basis', "
                + "b ->> 'decidedBy', b ->> 'approvedBy', b ->> 'destroyedBy', (b ->> 'at')::timestamptz FROM destruction_certificates d "
                + "CROSS JOIN LATERAL (SELECT d.body::jsonb AS b) j WHERE d.certificate_id = ?", rs -> new Head(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3),
                rs.getString(4), RecordsStore.instant(rs, 5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9), RecordsStore.instant(rs, 10)), id);
        if (heads.isEmpty()) {
            return Optional.empty();
        }
        Head h = heads.getFirst();
        String part = "SCHEDULE".equals(h.basis()) ? "schedule" : "erasure";
        Map<String, String> detail = new TreeMap<>();
        for (String[] kv : rows(c, "SELECT key, value FROM destruction_certificates d CROSS JOIN LATERAL jsonb_each_text(d.body::jsonb -> ?) WHERE d.certificate_id = ?",
                rs -> new String[] {rs.getString(1), rs.getString(2)}, part, id)) {
            detail.put(kv[0], kv[1]);
        }
        Map<String, Long> removed = new TreeMap<>();
        for (String[] kv : rows(c, "SELECT key, value FROM destruction_certificates d CROSS JOIN LATERAL jsonb_each_text(d.body::jsonb -> 'removed') WHERE d.certificate_id = ?",
                rs -> new String[] {rs.getString(1), rs.getString(2)}, id)) {
            removed.put(kv[0], Long.parseLong(kv[1]));
        }
        return Optional.of(new Certificate(id, h.card(), CallNumber.parse(h.callNumber()), h.edition(), h.keyId(), h.wiped(), h.basis(), detail, h.decided(),
                h.approved(), h.destroyed(), removed, h.at()));
    }
}
