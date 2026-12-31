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

    /** A proposed case's sealed names and reason, as its approver reads them before opening it. */
    record SubjectView(UUID caseId, List<String> names, String reason) {
        public SubjectView {
            names = List.copyOf(names);
        }

        @Override
        public String toString() {
            return "SubjectView[" + caseId + ", ••••]";
        }
    }

    /** The names and reason of a PROPOSED case, for a second person who may open it (change.approve, not the proposer); audited. */
    Optional<SubjectView> subject(UUID caseId, String actor);

    /** Every case, for dsar.manage; nothing for anyone else. */
    List<DsarCase> cases(String actor);

    /**
     * The case's places: every hit where {@link DsarHit#readable} (the words then come from the ordinary Edition read); elsewhere one row per
     * Edition and kind with no reference.
     */
    List<DsarHit> hits(UUID caseId, String actor);

    /** Marks a hit INCLUDED or EXCLUDED, once: the officer inside their scope, or the reviewer a dsar.review task names (one document only). */
    void review(UUID hit, HitReview review, String actor);

    /** What a dsar.review task shows its reviewer: one Edition's hits and the subject's identifiers, nothing of other hits. */
    Optional<ReviewTask> task(UUID task, String actor);

    void close(UUID caseId, String actor);
}
