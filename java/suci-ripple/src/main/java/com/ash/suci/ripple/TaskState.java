// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

/** A task's state ({@code tasks.state}). DONE and DISMISSED take one sentence of note, sealed; a shred dismisses an open task. */
public enum TaskState {
    OPEN, DONE, DISMISSED
}
