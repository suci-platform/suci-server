// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.retention;

/**
 * The sweep (work kind retention.sweep, under the lease retention-sweep with a fencing token): makes disposition items DUE, or HELD when the
 * Edition is held, and disposition.review tasks for the Volume's owner or its curators. It destroys nothing.
 */
public interface RetentionSweep {

    /** One pass while holding the lease's {@code fencingToken}; how many items it made. A stale token writes nothing. */
    int sweep(long fencingToken);
}
