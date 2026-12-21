// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.access;

import com.ash.suci.core.CallNumber;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A Library Card with the lines it was folded from (the Access Explorer). {@code scope} is the card enforcement uses, computed from exactly
 * these {@code lines}, so what is explained is what is enforced.
 */
public record Derivation(CardScope scope, List<Line> lines) {

    /** How a line reaches the principal: an ACL line naming it, an ACL line naming a group it is in, or a role (its own or a group's). */
    public enum Via { DIRECT, GROUP, ROLE }

    /**
     * One ACL line or role assignment that bears on the permission asked about.
     *
     * @param holder       the principal or group the line names
     * @param groupPath    the groups from the principal to {@code holder}, by the shortest way; empty when the line names the principal
     * @param id           the ACL event or the role assignment
     * @param role         the role, for {@link Via#ROLE}; else null
     * @param at           the node it applies from
     * @param installation the role is held over the whole installation ({@code at} is then each Library in turn)
     * @param permission   the Library Card permission of an ACL line, or the RBAC permission through which the role gives access
     */
    public record Line(Via via, String holder, List<String> groupPath, UUID id, String role, CallNumber at, boolean installation, Effect effect,
            String permission, String purpose, Instant validFrom, Instant validTo, Instant txFrom, Instant txTo, String grantedBy, UUID changeId) {

        public Line {
            groupPath = List.copyOf(groupPath);
        }

        /** The same line, reached through these groups. */
        public Line through(List<String> path) {
            return new Line(via == Via.ROLE ? via : path.isEmpty() ? Via.DIRECT : Via.GROUP, holder, path, id, role, at, installation, effect,
                    permission, purpose, validFrom, validTo, txFrom, txTo, grantedBy, changeId);
        }
    }

    public Derivation {
        lines = List.copyOf(lines);
    }
}
