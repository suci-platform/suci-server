// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import com.ash.suci.core.CallNumber;
import com.ash.suci.records.ReviewOutcome;
import java.util.List;
import java.util.UUID;

/**
 * Break-glass (owner decision 4, ruling 2). breakglass.request asks for READ at one node with a sealed reason; breakglass.approve, who is not
 * the requester, opens it (breakglass.open) for {@code suci.break-glass.hours}. EMERGENCY mode is built and off. Every read under a grant is
 * audited with its id beside the ordinary line (a read the person could have made without it is not marked). When it ends a
 * breakglass.review task lists the Call Numbers read under it, for a reviewer who is neither the requester nor the approver.
 */
public interface BreakGlass {

    /** Asks for a grant; the id of the proposed breakglass.open change (or, in EMERGENCY mode when it is on, the open grant's id). */
    UUID request(CallNumber node, String reason, BreakGlassMode mode, String actor);

    /** Closes a live grant now (tightening, at once). */
    void close(UUID grant, String actor);

    /** Judges an ended grant, once. */
    void review(UUID grant, ReviewOutcome outcome, String sentence, String actor);

    /** The Call Numbers read under a grant, for its reviewer only. */
    List<CallNumber> readUnder(UUID grant, String actor);

    /** Grants ended and not yet reviewed. */
    List<BreakGlassGrant> unreviewed(String actor);

    /** The live grants of the caller (the console's banner shows each with its end). */
    List<BreakGlassGrant> mine(String actor);

    /**
     * The sealed reason of a requested grant (by its change id) for those who may approve it, or of a grant for those who may review it; the
     * 404 of a missing grant for anyone else.
     */
    String reason(UUID changeOrGrant, String actor);
}
