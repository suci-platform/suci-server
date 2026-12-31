// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import com.ash.suci.records.ReviewOutcome;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Crossings (owner decision 3). Proposed with a sealed reason by the wall's manager (wall.manage over its nodes, standing in for the person's
 * manager: a person asking for themselves would learn from the answer that a wall exists, and the schema names no line manager); approved by
 * wall.cross.approve, never the person; at most {@code suci.walls.crossing-max-days}. An agent gets none. Ending early is at once; a
 * crossing.review task is made when it opens and is worked once it has ended.
 */
public interface Crossings {

    /** The id of the proposed wall.cross change for {@code person}. */
    UUID propose(UUID wall, String person, Duration length, String reason, String actor);

    /** Ends a live crossing now (tightening, at once, audited wall.cross.end). */
    void end(UUID crossing, String actor);

    /** Judges an ended crossing, once, by someone who is neither its person nor its approver. */
    void review(UUID crossing, ReviewOutcome outcome, String sentence, String actor);

    /** Crossings ended and not yet reviewed, for ripple.oversee's screen and breakglass.review (empty for anyone else). */
    List<Crossing> unreviewed(String actor);

    /** The caller's live crossings (the console's banner shows each with its end). */
    List<Crossing> mine(String actor);

    /**
     * The sealed reason of a proposed crossing (by its change id) for those who may approve it, or of a crossing for those who may review it;
     * the 404 of a missing crossing for anyone else.
     */
    String reason(UUID changeOrCrossing, String actor);
}
