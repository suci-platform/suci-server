// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * What the scope query reads of walls and break-glass for one principal at one point (the schema's walled_paths and break_glass_paths). The
 * walls lane wires it into the one place scope is made: READ's allowed set gains {@link #breakGlass} first, then loses {@link #walled}
 * ({@code CardScope.walledOff}), so break-glass never crosses a wall and every door inherits both. As of a past point the Time Machine asks
 * the point and now (S14), so an ended crossing gives nothing for the days it was live either.
 */
public interface WallScope {

    /** The nodes (with their subtrees) the principal is walled off from at {@code at}: every node of every wall OPEN then it is not inside. */
    List<CallNumber> walled(String principalId, AsOf at);

    /** The nodes break-glass opens to the principal for READ at {@code at}; empty for an agent. */
    List<CallNumber> breakGlass(String principalId, AsOf at);

    /**
     * When the answer for {@code now} next changes by time alone (the earliest end of a live crossing or grant), or empty when nothing ends by
     * time. A scope cached by epoch is cached no longer than this: an ending changes no row and moves no epoch.
     */
    Optional<Instant> liveUntil(String principalId, Instant now);
}
