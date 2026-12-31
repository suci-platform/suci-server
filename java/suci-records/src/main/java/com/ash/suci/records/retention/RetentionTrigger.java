// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.retention;

/** retention_schedules.trigger: what a period counts from. EVENT is cut line 4. */
public enum RetentionTrigger {
    /** The day the Edition was published. */
    PUBLISHED,
    /** The day the Edition stopped being the newest of its Volume. */
    SUPERSEDED,
    /** The day a recorded retention_events row of the schedule's concept happened to the Volume. */
    EVENT
}
