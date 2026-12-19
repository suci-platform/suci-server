// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence.epoch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import org.junit.jupiter.api.Test;

/** One principal naming many nodes keeps at most {@link NowAccess#NODES_PER_PRINCIPAL} of them cached, and pushes nobody else's out. */
class NowAccessBoundTest {

    @Test
    void onePrincipalCannotEvictAnother() throws Exception {
        try (EpochWorld world = new EpochWorld()) {
            EpochWorld.Node n = world.node("bound", true);
            assertTrue(n.clock.awaitListening(10_000));
            CallNumber theirs = world.wings.getFirst();
            n.access.permissionsAt("u1", theirs);
            n.access.rolesAt("u1", theirs);
            for (int i = 0; i < 3 * NowAccess.NODES_PER_PRINCIPAL; i++) {
                CallNumber node = CallNumber.parse("cn=N" + i + ",ou=S0,ou=W0,o=Bank");
                n.access.permissionsAt("u0", node);
                n.access.rolesAt("u0", node);
            }
            assertEquals(NowAccess.NODES_PER_PRINCIPAL + 1, n.access.permissions.size(), "u0's 256 nodes and u1's one");
            assertEquals(NowAccess.NODES_PER_PRINCIPAL + 1, n.access.roles.size());
            long hits = n.access.permissions.counts()[0];
            n.access.permissionsAt("u1", theirs);
            assertEquals(hits + 1, n.access.permissions.counts()[0], "u1's entry is still served from the cache");
        }
    }
}
