// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * DSAR cases (dsar.manage). Proposed with the subject's names and identifiers (sealed), opened by a second person (dsar.open), live for
 * {@code suci.dsar.case-days}. A case read without dsar.manage answers as a missing case.
 */
public interface DsarCases {

    /** A proposed case and the dsar.open change a second person approves. */
    record Proposal(UUID caseId, UUID changeId) {
    }

    /** Proposes a case; it waits PROPOSED. The reason is optional and kept sealed with the subject (the case's note). */
    Proposal propose(List<String> namesAndIdentifiers, String reason, String actor);

    Optional<DsarCase> read(UUID caseId, String actor);

    /** Every case, for dsar.manage; nothing for anyone else. */
    List<DsarCase> cases(String actor);

    /** The case's hits, every place, with words available only where {@link DsarHit#readable}. */
    List<DsarHit> hits(UUID caseId, String actor);

    /** Marks a hit INCLUDED or EXCLUDED, once: the officer inside their scope, or the reviewer a dsar.review task names (one document only). */
    void review(UUID hit, HitReview review, String actor);

    /** What a dsar.review task shows its reviewer: one Edition's hits and the subject's identifiers, nothing of other hits. */
    Optional<ReviewTask> task(UUID task, String actor);

    void close(UUID caseId, String actor);
}
