// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.diff.DiffViewer;
import java.util.Objects;
import java.util.Set;

/**
 * Who reads tasks, notices or runs, as the API builds it from the caller's Library Card now (ruling 5: nothing about who sees a task is
 * stored; it is worked out at read time, so a revoke takes effect at once).
 *
 * @param principal the caller
 * @param agent     an agent owns no task and gets no notice; it sees no task and no run
 * @param groups    the groups the caller is in now, transitively
 * @param read      where the caller holds content.read
 * @param curate    where the caller holds content.curate (a Shelf's editors: content.curate at its home)
 * @param taskWork  where the caller holds task.work
 * @param oversee   the caller holds ripple.oversee: runs are shown whole, the withheld count included
 * @param then      the caller's card as of an instant, built as the diff builds it ({@link DiffViewer#then}): a task's old and new values are
 *                  given only for an Edition the diff would show this caller ({@code DiffReader.shownTo}); null for the development stand-in
 */
public record Reader(String principal, boolean agent, Set<String> groups, Scope read, Scope curate, Scope taskWork, boolean oversee,
        DiffViewer.Then then) {

    public Reader {
        Objects.requireNonNull(principal, "principal");
        groups = Set.copyOf(groups);
        Objects.requireNonNull(read, "read");
        Objects.requireNonNull(curate, "curate");
        Objects.requireNonNull(taskWork, "taskWork");
    }

    /** A reader whom no as-of rule narrows, as the development stand-in: for this module's own tests. */
    Reader(String principal, boolean agent, Set<String> groups, Scope read, Scope curate, Scope taskWork, boolean oversee) {
        this(principal, agent, groups, read, curate, taskWork, oversee, null);
    }
}
