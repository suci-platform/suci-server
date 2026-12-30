// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.ripple;

import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Permission;
import com.ash.suci.ripple.Reader;
import com.ash.suci.ripple.RippleVocabulary;
import com.ash.suci.ripple.Scope;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * Builds the {@link Reader} of one request from the caller's Library Card now (ruling 5: who sees a task is worked out at read time, so a
 * revoke takes effect at once). Every scope comes from the rules the other doors apply; the ripple decides no access of its own.
 *
 * <ul>
 * <li><b>read</b> and <b>curate</b>: the caller's card for READ and CURATE now ({@link AccessControl#scope}); an agent's read is met with every
 * person behind it ({@link Authority#scope}).</li>
 * <li><b>groups</b>: the identities of the card, without the caller (group memberships, transitive, now).</li>
 * <li><b>taskWork</b>: the subtrees under a role, valid now, whose role gives {@code task.work} to one of those identities.</li>
 * <li><b>oversee</b>: {@code ripple.oversee}, by {@link Authority#power}.</li>
 * <li>An <b>agent</b> owns no task, gets no notice and sees no run: only its read scope is filled, for a Volume's owner.</li>
 * </ul>
 * No state of its own: safe to share.
 */
@Component
public class RippleReaders {

    private final Authority authority;
    private final AccessControl access;
    private final DataSource ds;

    public RippleReaders(Authority authority, AccessControl access, DataSource ds) {
        this.authority = authority;
        this.access = access;
        this.ds = ds;
    }

    public Reader of(String who) {
        if (authority.standIn(who)) {
            return new Reader(who, false, Set.of(), Scope.ALL, Scope.ALL, Scope.ALL, true);
        }
        Instant now = Instant.now();
        if ("AGENT".equals(authority.profile(who).kind())) {
            SubtreeScope read = authority.scope(who, Permission.READ, Authority.now());
            return new Reader(who, true, Set.of(), Scope.of(read.allowed(), read.denied()), Scope.NONE, Scope.NONE, false);
        }
        CardScope read = access.scope(who, Permission.READ, Authority.now());
        CardScope curate = access.scope(who, Permission.CURATE, Authority.now());
        Set<String> groups = new HashSet<>(read.identities());
        groups.remove(who);
        return new Reader(who, false, groups, Scope.of(read), Scope.of(curate), taskWork(read.identities(), now),
                authority.power(who, RippleVocabulary.OVERSEE));
    }

    /** Where any of {@code ids} holds {@code task.work} now: the nodes of its roles (an installation-wide role covers every Library). */
    private Scope taskWork(Set<String> ids, Instant now) {
        List<CallNumber> at = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT DISTINCT n.call_number FROM role_assignments ra "
                + "JOIN role_permissions rp ON rp.role_id = ra.role_id AND rp.permission = ? "
                + "JOIN library_nodes n ON n.ltree_path = ra.scope_path OR (nlevel(ra.scope_path) = 0 AND n.node_type = 'LIBRARY') "
                + "WHERE ra.principal_id = ANY (?) AND ra.valid_from <= ? AND (ra.valid_to IS NULL OR ra.valid_to > ?) "
                + "AND ra.tx_from <= ? AND (ra.tx_to IS NULL OR ra.tx_to > ?)")) {
            ps.setString(1, RippleVocabulary.TASK_WORK);
            ps.setArray(2, c.createArrayOf("text", ids.toArray()));
            for (int i = 3; i <= 6; i++) {
                ps.setObject(i, now.atOffset(ZoneOffset.UTC));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    at.add(CallNumber.parse(rs.getString(1)));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The caller's task.work scope could not be read.", e);
        }
        return Scope.of(at, List.of());
    }
}
