// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import com.ash.suci.core.CallNumber;
import java.util.UUID;

/**
 * A place where a case's subject is named: references only. The officer sees every place (Call Number, Edition, kind), walls included;
 * {@code readable} says whether the officer's own scope reads it, and only then may the words be fetched, through the ordinary passage read.
 */
public record DsarHit(UUID id, UUID caseId, UUID cardId, CallNumber volume, Integer edition, HitKind kind, Integer tier, Integer ordinal, long[] quad,
        UUID answerId, Long auditId, HitReview review, boolean readable) {
}
