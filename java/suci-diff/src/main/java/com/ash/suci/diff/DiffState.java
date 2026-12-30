// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

/**
 * A stored diff's state ({@code edition_diffs.state}): PENDING (a {@code diff.compute} job makes it), DONE, FAILED (the job's error says why),
 * TOO_LARGE (over {@link Caps#MAX_PASSAGES} passages an Edition: no items, one sentence). The algorithm itself answers DONE or TOO_LARGE only.
 */
public enum DiffState {
    PENDING, DONE, FAILED, TOO_LARGE
}
