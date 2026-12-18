// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.cluster;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Coordination between N stateless Sūci servers through the shared database only (ADR-018): membership by heartbeat, and leases with
 * fencing tokens for singleton jobs. All times are the database's clock, so servers' clocks need not agree.
 */
public interface Cluster {

    /** Joins (or rejoins after a restart) as this node. */
    Member join(String nodeId, String address, String version);

    /** Marks the node ready (or not) to serve traffic. */
    void ready(String nodeId, boolean ready);

    /** Records a heartbeat. False when the node was reaped meanwhile: it must rejoin, and must treat every lease it held as lost. */
    boolean heartbeat(String nodeId);

    /** Leaves cleanly: its leases are released at once. */
    void leave(String nodeId);

    /** Members whose last heartbeat is within {@code staleAfter}. */
    List<Member> live(Duration staleAfter);

    /** Removes members silent for longer than {@code staleAfter}; their leases become free. Returns how many. */
    int reap(Duration staleAfter);

    /** Takes the lease if it is free or expired (a new, higher fencing token), or extends it if this node already holds it (same token). */
    Optional<Lease> acquire(String leaseName, String nodeId, Duration ttl);

    /** Extends a held lease. Empty when it was lost (expired and taken, or reaped): stop the job at once. */
    Optional<Lease> renew(Lease lease, Duration ttl);

    /** Gives the lease up. */
    void release(Lease lease);
}
