// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.certificates;

import com.ash.suci.core.CallNumber;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * What a certificate of destruction says (its canonical JSON is the signed body): the card, its Call Number and Edition number, the key and
 * when its wrapped key was wiped, the basis (a schedule's code, version and citation, or an erasure request), the three people, the count of
 * derived rows removed by kind, the instant, and {@link com.ash.suci.records.RecordsVocabulary#CERTIFICATE_LIMITS}. Never a title, any text,
 * or any hash of the content: a hash of destroyed text lets anyone with a copy prove what was destroyed.
 *
 * @param basis a schedule ({@code "schedule"}: code, version, citation) or an erasure ({@code "erasure"}: request id, basis)
 */
public record Certificate(UUID id, UUID cardId, CallNumber callNumber, int edition, String keyId, Instant keyWipedAt, Map<String, String> basis,
        String decidedBy, String approvedBy, String destroyedBy, Map<String, Long> removed, Instant at) {
    public Certificate {
        basis = Map.copyOf(basis);
        removed = Map.copyOf(removed);
    }
}
