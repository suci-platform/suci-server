// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import com.ash.suci.core.CallNumber;
import java.util.List;
import java.util.UUID;

/**
 * A dsar.review task as its reviewer sees it (S17 §6): the hits of one case in one Edition of a document the reviewer owns or curates and can
 * read, and the subject's names and identifiers to judge them by. Nothing of the case's other hits, its officer's scope or its count.
 */
public record ReviewTask(UUID taskId, UUID caseId, UUID cardId, CallNumber volume, int edition, List<String> identifiers, List<DsarHit> hits) {
    public ReviewTask {
        identifiers = List.copyOf(identifiers);
        hits = List.copyOf(hits);
    }

    @Override
    public String toString() {
        return "ReviewTask[" + taskId + ", case " + caseId + ", " + hits.size() + " hits]";
    }
}
