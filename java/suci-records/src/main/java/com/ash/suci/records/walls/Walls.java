// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import com.ash.suci.core.CallNumber;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Managing walls (wall.manage, without being inside). What tightens applies at once and is audited (wall.open or wall.change, ALLOWED, DENIED
 * or FAILED, never a reason's text); what loosens returns the id of a proposed change a second person approves. Reads without wall.manage
 * (and, for insiders, audit.read) answer as for a missing wall.
 */
public interface Walls {

    /** Opens a wall around {@code nodes} with its first insiders; the id of the proposed wall.open change. */
    UUID proposeOpen(String code, List<CallNumber> nodes, List<Insider> insiders, String reason, String actor);

    /** Adds a node to an open wall, at once. */
    void addNode(UUID wall, CallNumber node, String actor);

    /** Proposes removing a node (wall.node.remove). */
    UUID proposeRemoveNode(UUID wall, CallNumber node, String reason, String actor);

    /** Removes an insider, at once. */
    void removeInsider(UUID wall, Insider insider, String actor);

    /** Proposes adding an insider (wall.insider.add). */
    UUID proposeAddInsider(UUID wall, Insider insider, String reason, String actor);

    /** Proposes closing the wall (wall.close). */
    UUID proposeClose(UUID wall, String reason, String actor);

    Optional<Wall> wall(UUID wall, String actor);

    List<Wall> walls(String actor);

    /** The insiders, only for wall.manage or audit.read. */
    List<Insider> insiders(UUID wall, String actor);
}
