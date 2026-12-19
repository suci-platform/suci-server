// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence.epoch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * A revocation "now" is stamped by the database's clock, the one caches read, so a read after the revocation returns denies whatever the
 * server's own clock says. Shown against a server clock 5 seconds ahead of the database: stamping its {@code Instant.now()} would leave the
 * grant open for those 5 seconds by the database's clock; passing null closes it at once.
 */
class RevocationClockTest {

    static final long AHEAD_MS = 5_000;

    /** A JVM clock running ahead of the database (an NTP step, a drifting host). */
    static Instant jvmNow() {
        return Instant.now().plusMillis(AHEAD_MS);
    }

    @Test
    void aReadAfterTheRevocationDeniesEvenWithTheServerClockAhead() throws Exception {
        try (EpochWorld world = new EpochWorld()) {
            EpochWorld.Node n = world.node("clock", true);
            assertTrue(n.clock.awaitListening(10_000));
            CallNumber wing = world.wings.getFirst();
            CallNumber stack = world.stacks.getFirst();

            // what the old callers did: the end stamped with the server's clock stays open by the database's clock
            UUID skewed = world.direct.grant(AclEntry.of(wing, "u3", Permission.READ, Effect.ALLOW, Instant.now().minusSeconds(1), "root", "t")).id();
            assertTrue(n.access.scope("u3", Permission.READ).covers(wing));
            world.direct.endGrant(skewed, jvmNow(), "root", "t");
            assertTrue(n.access.scope("u3", Permission.READ).covers(wing), "the hazard: still open by the database's clock");

            // ACL line, ended now by the database's clock
            UUID line = world.direct.grant(AclEntry.of(wing, "u4", Permission.READ, Effect.ALLOW, Instant.now().minusSeconds(1), "root", "t")).id();
            assertTrue(n.access.scope("u4", Permission.READ).covers(wing));
            world.direct.endGrant(line, null, "root", "t");
            assertFalse(n.access.scope("u4", Permission.READ).covers(wing), "an ended grant denies at once");

            // membership
            world.direct.grant(AclEntry.of(stack, "g2", Permission.READ, Effect.ALLOW, Instant.now().minusSeconds(1), "root", "t"));
            world.direct.addMember("g2", "u5", Instant.now().minusSeconds(1));
            assertTrue(n.access.scope("u5", Permission.READ).covers(stack));
            world.direct.endMembership("g2", "u5", null);
            assertFalse(n.access.scope("u5", Permission.READ).covers(stack), "a leaver denies at once");

            // role
            UUID role = world.direct.assignRole("u2", "reader", stack, Instant.now().minusSeconds(1), "root").id();
            assertTrue(n.access.rolesAt("u2", stack).contains("reader"));
            assertTrue(n.access.scope("u2", Permission.READ).covers(stack));
            world.direct.endRole(role, null, "root");
            assertFalse(n.access.rolesAt("u2", stack).contains("reader"), "an ended role denies at once");
            assertFalse(n.access.scope("u2", Permission.READ).covers(stack));
        }
    }
}
