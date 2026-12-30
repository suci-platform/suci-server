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
 * <p>The schema's certificate_body_ok holds the body to this shape: named keys only, each typed; {@code schedule} and {@code erasure} closed;
 * no key twice; no string with 32 hex digits or 43 base64 characters in a row; {@code limits} at most 300 characters. Name the removed kinds
 * like {@code chunks}, {@code facts}: a kind naming a passage, text, content, a hash or a body is refused. The Call Number, Edition and key
 * are compared with the card on insert, and the card must already be shredded.
 *
 * @param basis  {@code SCHEDULE} or {@code ERASURE}
 * @param detail for SCHEDULE: {@code code}, {@code version}, {@code citation}; for ERASURE: {@code requestId}, {@code basis} (DSAR, RETENTION, ORDER)
 */
public record Certificate(UUID id, UUID cardId, CallNumber callNumber, int edition, String keyId, Instant keyWipedAt, String basis,
        Map<String, String> detail, String decidedBy, String approvedBy, String destroyedBy, Map<String, Long> removed, Instant at) {
    public Certificate {
        if (!"SCHEDULE".equals(basis) && !"ERASURE".equals(basis)) {
            throw new IllegalArgumentException("A certificate's basis is SCHEDULE or ERASURE.");
        }
        detail = Map.copyOf(detail);
        removed = Map.copyOf(removed);
    }
}
