// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.certificates;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

/**
 * Issuing, reading and checking certificates. Issued on the destroying transaction's connection, in the transaction that marks the item or
 * erased Edition DESTROYED. Read with retention.manage or audit.read; anyone else hears the 404 of a missing certificate.
 */
public interface Certificates {

    /** Writes and signs one on {@code c}'s transaction; its id. */
    UUID issue(Connection c, Certificate certificate) throws SQLException;

    Optional<Certificate> read(UUID id, String actor);

    /** The signed body as stored (canonical JSON), for {@code suci-admin certificate verify}. */
    Optional<byte[]> body(UUID id, String actor);

    /** Whether a body and its signature verify offline against the signing key's public halves; a changed byte does not. */
    boolean verify(byte[] body, byte[] signature, byte[] mlDsaPublic, byte[] ed25519Public);
}
