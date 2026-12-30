// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import com.ash.suci.records.ReviewOutcome;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Crossings (owner decision 3). Proposed by the person or their manager with a sealed reason; approved by wall.cross.approve, never the
 * person; at most {@code suci.walls.crossing-max-days}. An agent gets none. Ending early is at once; a crossing.review task follows its end.
 */
public interface Crossings {

    /** The id of the proposed wall.cross change for {@code person}. */
    UUID propose(UUID wall, String person, Duration length, String reason, String actor);

    /** Ends a live crossing now (tightening, at once, audited wall.cross.end). */
    void end(UUID crossing, String actor);

    /** Judges an ended crossing, once, by someone who is neither its person nor its approver. */
    void review(UUID crossing, ReviewOutcome outcome, String sentence, String actor);

    /** Crossings ended and not yet reviewed, for ripple.oversee's screen and breakglass.review. */
    List<Crossing> unreviewed(String actor);
}
