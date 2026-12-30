// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.ripple;

import com.ash.suci.app.diff.DiffViewers;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Permission;
import com.ash.suci.ripple.Reader;
import com.ash.suci.ripple.RippleVocabulary;
import com.ash.suci.ripple.Scope;
import java.util.HashSet;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Builds the {@link Reader} of one request from the caller's Library Card now (ruling 5: who sees a task is worked out at read time, so a
 * revoke takes effect at once). Every scope comes from the rules the other doors apply; the ripple decides no access of its own.
 *
 * <ul>
 * <li><b>read</b> and <b>curate</b>: the caller's card for READ and CURATE now ({@link AccessControl#scope}); an agent's read is met with every
 * person behind it ({@link Authority#scope}).</li>
 * <li><b>groups</b>: the identities of the card, without the caller (group memberships, transitive, now).</li>
 * <li><b>taskWork</b>: where the caller holds {@code task.work}, by {@link Authority#where}, the rule of {@link Authority#holds}.</li>
 * <li><b>oversee</b>: {@code ripple.oversee}, by {@link Authority#power}.</li>
 * <li><b>then</b>: the caller's card as of an instant, built by {@link DiffViewers} exactly as the diff door builds it (met with every person
 * behind an agent), so a task's old and new values are given by the diff's rule (S16 ruling 1 of the leakage v10 review).</li>
 * <li>An <b>agent</b> owns no task, gets no notice and sees no run: only its read scope is filled, for a Volume's owner.</li>
 * </ul>
 * No state of its own: safe to share.
 */
@Component
public class RippleReaders {

    private final Authority authority;
    private final AccessControl access;
    private final DiffViewers viewers;

    public RippleReaders(Authority authority, AccessControl access, DiffViewers viewers) {
        this.authority = authority;
        this.access = access;
        this.viewers = viewers;
    }

    public Reader of(String who) {
        if (authority.standIn(who)) {
            return new Reader(who, false, Set.of(), Scope.ALL, Scope.ALL, Scope.ALL, true, null);
        }
        if ("AGENT".equals(authority.profile(who).kind())) {
            SubtreeScope read = authority.scope(who, Permission.READ, Authority.now());
            return new Reader(who, true, Set.of(), Scope.of(read.allowed(), read.denied()), Scope.NONE, Scope.NONE, false, viewers.of(who).then());
        }
        CardScope read = access.scope(who, Permission.READ, Authority.now());
        CardScope curate = access.scope(who, Permission.CURATE, Authority.now());
        Set<String> groups = new HashSet<>(read.identities());
        groups.remove(who);
        SubtreeScope work = authority.where(who, RippleVocabulary.TASK_WORK);
        return new Reader(who, false, groups, Scope.of(read), Scope.of(curate), Scope.of(work.allowed(), work.denied()),
                authority.power(who, RippleVocabulary.OVERSEE), viewers.of(who).then());
    }
}
