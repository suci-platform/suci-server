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

    /**
     * Opens a wall around {@code nodes} at once, with no insiders (ruling 8: opening only takes away); its id. The first insiders, who
     * would otherwise lose their own desk's documents, come through {@link #proposeInsiders}: one wall.open change a second person approves.
     * A {@code reason}, when given, is kept sealed on the OPEN row; it is not required.
     */
    UUID open(String code, List<CallNumber> nodes, String reason, String actor);

    /** Proposes the first insiders of a wall just opened; the id of the wall.open change that names them. */
    UUID proposeInsiders(UUID wall, List<Insider> insiders, String reason, String actor);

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
