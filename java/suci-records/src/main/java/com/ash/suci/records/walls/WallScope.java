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
 * ({@code CardScope.walledOff}), so break-glass never crosses a wall and every door inherits both.
 *
 * <p>For the walls lane (S17 review L1, a gate item): applying walls in {@code PgAccessControl.scope} alone is not enough. Apply them in
 * {@code fold}, so {@code scope} and {@code derive} agree, and in {@code permissionsAt}, so {@code Authority.holds}/{@code require} give no
 * CONTENT permission at a walled node to a curator or an administrator either. Add break-glass to READ lines only, before
 * {@code walledOff} (the schema does not enforce the order). Bound the {@code NowAccess} caches by {@link #liveUntil}. Leakage v11 includes a
 * {@code holds} door, and {@code candidates}/{@code derive} never name insiders.
 *
 * <p>Points in time (L2): ask at (known, known) for the past and at (now, now) for the present, never at (then, now): wall rows are closed in
 * transaction time, so (then, known = now) forgets a wall that has closed since. The Time Machine's rule (S14) intersects the two answers.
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
