// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.access;

import com.ash.suci.core.CallNumber;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Library Cards and RBAC (F-DIR-02/03, F-RBAC-01..03): what is stored, not how. Everything is bitemporal: a change never rewrites history;
 * it closes the old record (as known from now on) and records the new one, so any past date can still be answered as it was then.
 *
 * <p>Effective access of a principal for a permission, as of a point = (ACL ALLOWs + role grants, for the principal and every group it is in,
 * transitively) − (ACL DENYs for any of them). DENY always wins. Roles give content permissions through their RBAC permissions:
 * {@code content.read} → READ, {@code content.write} → WRITE, {@code content.curate} → CURATE.
 */
public interface AccessControl {

    /** Adds a principal. Refused if it exists. */
    void addPrincipal(String principalId, PrincipalKind kind, String displayName);

    /** The principal joins a group from {@code validFrom}. Refused if the group is not a GROUP, or it would make a cycle. */
    void addMember(String groupId, String memberId, Instant validFrom);

    /** The membership ends at {@code validTo} (a leaver). The past keeps it. */
    void endMembership(String groupId, String memberId, Instant validTo);

    /** Stores an ACL line; returns it with its id. The node must exist. */
    AclEntry grant(AclEntry entry);

    /** Ends an ACL line at {@code validTo}, recording who and why. */
    void endGrant(UUID aclId, Instant validTo, String by, String reason);

    /** Assigns a role over a subtree. Refused when it conflicts with a role the principal holds over an overlapping subtree (separation of duties). */
    RoleAssignment assignRole(String principalId, String roleId, CallNumber scope, Instant validFrom, String grantedBy);

    /** Ends a role assignment at {@code validTo}. */
    void endRole(UUID assignmentId, Instant validTo, String by);

    /** The principal's Library Card for one permission at one point (see the class comment). */
    CardScope scope(String principalId, Permission permission, AsOf asOf);

    /** Shorthand: may the principal use the permission on the node at that point? */
    default boolean can(String principalId, Permission permission, CallNumber node, AsOf asOf) {
        return scope(principalId, permission, asOf).covers(node);
    }

    /** The RBAC permissions (e.g. {@code acl.manage}) the principal holds over the node at that point, through its roles. */
    Set<String> permissionsAt(String principalId, CallNumber node, AsOf asOf);

    /** Every ACL line and role assignment that is or was effective for the principal at that point, for the access explorer. */
    List<AclEntry> aclLines(String principalId, AsOf asOf);
}
