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

    /** The membership ends at {@code validTo} (a leaver); null: now, by the database's clock (what caches compare with). The past keeps it. */
    void endMembership(String groupId, String memberId, Instant validTo);

    /** Stores an ACL line; returns it with its id. The node must exist. */
    AclEntry grant(AclEntry entry);

    /** Ends an ACL line at {@code validTo} (null: now, by the database's clock), recording who and why. */
    void endGrant(UUID aclId, Instant validTo, String by, String reason);

    /**
     * Assigns a role over a subtree ({@code scope}; null for the whole installation). Refused when it conflicts with a role the principal
     * holds over an overlapping subtree (separation of duties), and when {@code grantedBy} is the principal: no one grants themselves a
     * role; that is {@link #proposeRole} and a second person's {@link #approveRole} (four eyes). Who may grant which level is the caller's rule.
     */
    RoleAssignment assignRole(String principalId, String roleId, CallNumber scope, Instant validFrom, String grantedBy);

    /** Records a proposed role assignment (admin_changes, kind role.assign) for a second person to approve; returns the change id. */
    UUID proposeRole(String principalId, String roleId, CallNumber scope, String reason, String proposedBy);

    /** Approves and applies a proposed role assignment. Refused for its proposer and for the person receiving the role (four eyes). */
    RoleAssignment approveRole(UUID changeId, String approvedBy);

    /** A role's level: NODE (held at any node, granted by role.assign there) or PLATFORM (granted only with role.manage). */
    RoleLevel roleLevel(String roleId);

    /** The RBAC permissions the principal holds over the whole installation (roles assigned at the empty path), e.g. role.manage. */
    Set<String> installationPermissions(String principalId, AsOf asOf);

    /** The roles the principal holds over the node at that point (directly or through a group). */
    Set<String> rolesAt(String principalId, CallNumber node, AsOf asOf);

    /** Who holds the role (directly) at that point. */
    Set<String> holders(String roleId, AsOf asOf);

    /** Ends a role assignment at {@code validTo} (null: now, by the database's clock). */
    void endRole(UUID assignmentId, Instant validTo, String by);

    /** The principal's Library Card for one permission at one point (see the class comment). */
    CardScope scope(String principalId, Permission permission, AsOf asOf);

    /** {@link #scope} together with the lines it was folded from, each with how it reaches the principal. */
    Derivation derive(String principalId, Permission permission, AsOf asOf);

    /**
     * Who may have the permission at the node: the principals and groups a line at or above it names, or, given a {@code group}, its direct
     * members. In order of id, from after {@code after} (null: the start), at most {@code limit}. DENYs are not applied: ask {@link #derive}.
     */
    List<String> candidates(CallNumber node, Permission permission, AsOf asOf, String group, String after, int limit);

    /** Shorthand: may the principal use the permission on the node at that point? */
    default boolean can(String principalId, Permission permission, CallNumber node, AsOf asOf) {
        return scope(principalId, permission, asOf).covers(node);
    }

    /** The RBAC permissions (e.g. {@code acl.manage}) the principal holds over the node at that point, through its roles. */
    Set<String> permissionsAt(String principalId, CallNumber node, AsOf asOf);

    /** Every ACL line and role assignment that is or was effective for the principal at that point, for the access explorer. */
    List<AclEntry> aclLines(String principalId, AsOf asOf);
}
