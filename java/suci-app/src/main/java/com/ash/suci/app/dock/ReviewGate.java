// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.dock;

import com.ash.suci.persistence.PgDock;
import java.util.UUID;

/**
 * Asked by the Dock before it writes anything derived from an Edition (S17 §7). True: the Edition owes a review, so it is held with reason
 * REVIEW and the claimed work is closed. False: go on.
 */
@FunctionalInterface
public interface ReviewGate {

    boolean hold(PgDock.Work work, String node, UUID acquisition, UUID card, String acquiredBy);
}
