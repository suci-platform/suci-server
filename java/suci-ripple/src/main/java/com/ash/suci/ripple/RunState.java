// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

/** A ripple run's state ({@code ripple_runs.state}). A DONE run never changes, except that a shred takes its diff away. */
public enum RunState {
    PENDING, RUNNING, DONE, FAILED
}
