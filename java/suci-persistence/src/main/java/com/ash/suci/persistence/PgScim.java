// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * What the bank's identity provider may do through SCIM 2.0 (Sprint 8): make and change people and groups, and group membership. Never a
 * right: roles and ACL lines are not touched except to end them when someone leaves. SCIM sees and changes only what SCIM made
 * ({@code provisioned_by} set); every other principal answers "not found", so an IdP cannot adopt or alter an administrator. Every
 * change is one transaction with its audit line (source SCIM).
 */
public final class PgScim {

    /** A refusal with the SCIM error it becomes. */
    public static final class Refusal extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int status;
        private final String scimType;

        public Refusal(int status, String scimType, String message) {
            super(message);
            this.status = status;
            this.scimType = scimType;
        }

        public int status() {
            return status;
        }

        public String scimType() {
            return scimType;
        }
    }

    public record UserRow(String id, String externalId, String userName, String displayName, String email, boolean active, Instant created,
            Instant modified, long version, List<String> groups) {
    }

    public record GroupRow(String id, String externalId, String displayName, Instant created, long version, List<String> members) {
    }

    public record Page<T>(long total, List<T> items) {
    }

    /** What to do to a group's members: add, remove, replace the set, or remove all. */
    public record MemberOp(String kind, List<String> ids) {
        public static MemberOp add(List<String> ids) {
            return new MemberOp("add", ids);
        }

        public static MemberOp remove(List<String> ids) {
            return new MemberOp("remove", ids);
        }

        public static MemberOp replace(List<String> ids) {
            return new MemberOp("replace", ids);
        }
    }

    /** A group after a change, and the membership changes held for approval instead of applied. */
    public record GroupResult(GroupRow group, List<UUID> pending) {
    }

    public record Pending(UUID changeId, String group, String member, Instant proposedAt) {
    }

    private static final int MAX_TEXT = 256;
    private static final String USER = "SELECT principal_id, external_id, user_name, display_name, email, active, created_at, "
            + "COALESCE(deactivated_at, created_at), scim_version FROM principals WHERE kind = 'USER' AND provisioned_by IS NOT NULL";
    private static final String GROUP = "SELECT principal_id, external_id, display_name, created_at, scim_version FROM principals "
            + "WHERE kind = 'GROUP' AND provisioned_by IS NOT NULL AND active";

    private final DataSource ds;
    private final String nodeId;

    public PgScim(DataSource ds, String nodeId) {
        this.ds = ds;
        this.nodeId = nodeId;
    }

    // ------------------------------------------------------------------------------------------------------------------- who may call

    /** Whether this is an active SERVICE principal holding scim.provision at the installation (the one place that decides it). */
    public boolean provisioner(String principalId) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT 1 FROM principals p JOIN role_assignments ra "
                + "ON ra.principal_id = p.principal_id JOIN role_permissions rp ON rp.role_id = ra.role_id AND rp.permission = 'scim.provision' "
                + "WHERE p.principal_id = ? AND p.kind = 'SERVICE' AND p.active AND ra.tx_to IS NULL AND ra.valid_from <= now() "
                + "AND (ra.valid_to IS NULL OR ra.valid_to > now()) AND nlevel(ra.scope_path) = 0 LIMIT 1")) {
            bind(ps, principalId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read roles: " + e.getMessage(), e);
        }
    }

    /** A line of the audit log, outside any change (a refusal). */
    public void audit(String principal, String action, String target, String outcome, String note) {
        try (Connection c = ds.getConnection()) {
            audit(c, principal, action, target, outcome, note);
        } catch (SQLException e) {
            throw new IllegalStateException("the audit log refused a line: " + e.getMessage(), e);
        }
    }

    private void audit(Connection c, String principal, String action, String target, String outcome, String note) throws SQLException {
        exec(c, "INSERT INTO audit_log (principal_id, action, target, outcome, detail, node_id) VALUES (?, ?, ?, ?, "
                + "jsonb_build_object('source', 'SCIM', 'note', ?::text), ?)", principal, action, target, outcome, note, nodeId);
    }

    /**
     * Makes the identity provider's client in one transaction: the SERVICE principal and the proposal of its provisioner role (a second
     * person approves it). Either both exist or neither does. Refused (409) when the name is taken.
     */
    public UUID createProvisioner(String by, String name) {
        return tx(c -> {
            if (exec(c, "INSERT INTO principals (principal_id, kind, display_name) VALUES (?, 'SERVICE', ?) ON CONFLICT DO NOTHING", name,
                    "SCIM provisioner " + name) != 1) {
                throw new Refusal(409, "uniqueness", "there is a principal " + name + " already");
            }
            return UUID.fromString(one(c, "INSERT INTO admin_changes (kind, payload, proposed_by, reason) VALUES ('role.assign', jsonb_build_object("
                    + "'principal', ?::text, 'role', 'provisioner', 'scope', NULL::text), ?, 'SCIM provisioner for the identity provider') "
                    + "RETURNING change_id::text", name, by).orElseThrow());
        });
    }

    /** Whether this is a SERVICE principal that holds, held or was proposed the provisioner role: the only keys SCIM's set-up may revoke. */
    public boolean provisionerOrProposed(String principalId) {
        return tx(c -> one(c, "SELECT 1 FROM principals p WHERE p.principal_id = ? AND p.kind = 'SERVICE' AND (EXISTS (SELECT 1 FROM role_assignments ra "
                + "WHERE ra.principal_id = p.principal_id AND ra.role_id = 'provisioner') OR EXISTS (SELECT 1 FROM admin_changes ch WHERE ch.kind = 'role.assign' "
                + "AND ch.payload->>'principal' = p.principal_id AND ch.payload->>'role' = 'provisioner'))", principalId).isPresent());
    }

    // ----------------------------------------------------------------------------------------------------------------------- reading

    public Optional<UserRow> user(String id) {
        return tx(c -> user(c, id));
    }

    public Page<UserRow> users(Map<String, String> filter, int startIndex, int count) {
        return tx(c -> {
            Where w = where(filter, true);
            long total = scalar(c, "SELECT count(*) FROM (" + USER + w.sql + ") q", w.args.toArray());
            List<UserRow> out = new ArrayList<>();
            if (count > 0) {
                List<Object> args = new ArrayList<>(w.args);
                args.add(count);
                args.add(startIndex - 1);
                try (PreparedStatement ps = c.prepareStatement(USER + w.sql + " ORDER BY created_at, principal_id LIMIT ? OFFSET ?")) {
                    bind(ps, args.toArray());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(userRow(c, rs));
                        }
                    }
                }
            }
            return new Page<>(total, out);
        });
    }

    public Optional<GroupRow> group(String id) {
        return tx(c -> group(c, id));
    }

    public Page<GroupRow> groups(Map<String, String> filter, int startIndex, int count) {
        return tx(c -> {
            Where w = where(filter, false);
            long total = scalar(c, "SELECT count(*) FROM (" + GROUP + w.sql + ") q", w.args.toArray());
            List<GroupRow> out = new ArrayList<>();
            if (count > 0) {
                List<Object> args = new ArrayList<>(w.args);
                args.add(count);
                args.add(startIndex - 1);
                try (PreparedStatement ps = c.prepareStatement(GROUP + w.sql + " ORDER BY created_at, principal_id LIMIT ? OFFSET ?")) {
                    bind(ps, args.toArray());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(groupRow(c, rs));
                        }
                    }
                }
            }
            return new Page<>(total, out);
        });
    }

    private record Where(String sql, List<Object> args) {
    }

    private static Where where(Map<String, String> filter, boolean user) {
        StringBuilder sql = new StringBuilder();
        List<Object> args = new ArrayList<>();
        for (var e : filter.entrySet()) {
            switch (e.getKey()) {
                case "id" -> sql.append(" AND principal_id = ?");
                case "externalId" -> sql.append(" AND external_id = ?");
                case "displayName" -> sql.append(" AND lower(display_name) = lower(?)");
                case "userName" -> {
                    if (!user) {
                        throw new Refusal(400, "invalidFilter", "a group has no userName");
                    }
                    sql.append(" AND lower(user_name) = lower(?)");
                }
                default -> throw new Refusal(400, "invalidFilter", "cannot filter on " + e.getKey());
            }
            args.add(e.getValue());
        }
        return new Where(sql.toString(), args);
    }

    private Optional<UserRow> user(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(USER + " AND principal_id = ?")) {
            bind(ps, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(userRow(c, rs)) : Optional.empty();
            }
        }
    }

    private Optional<GroupRow> group(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(GROUP + " AND principal_id = ?")) {
            bind(ps, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(groupRow(c, rs)) : Optional.empty();
            }
        }
    }

    private UserRow userRow(Connection c, ResultSet rs) throws SQLException {
        String id = rs.getString(1);
        return new UserRow(id, rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getBoolean(6), rs.getTimestamp(7).toInstant(),
                rs.getTimestamp(8).toInstant(), rs.getLong(9), strings(c, "SELECT gm.group_id FROM group_members gm JOIN principals g ON g.principal_id = gm.group_id "
                        + "AND g.provisioned_by IS NOT NULL AND g.active WHERE gm.member_id = ? AND gm.source = 'SCIM' AND gm.tx_to IS NULL AND gm.valid_from <= now() "
                        + "AND (gm.valid_to IS NULL OR gm.valid_to > now()) ORDER BY gm.group_id", id));
    }

    private GroupRow groupRow(Connection c, ResultSet rs) throws SQLException {
        String id = rs.getString(1);
        return new GroupRow(id, rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant(), rs.getLong(5), scimMembers(c, id));
    }

    private List<String> scimMembers(Connection c, String group) throws SQLException {
        return strings(c, "SELECT gm.member_id FROM group_members gm JOIN principals u ON u.principal_id = gm.member_id AND u.kind = 'USER' "
                + "AND u.provisioned_by IS NOT NULL WHERE gm.group_id = ? AND gm.source = 'SCIM' AND gm.tx_to IS NULL AND gm.valid_from <= now() "
                + "AND (gm.valid_to IS NULL OR gm.valid_to > now()) ORDER BY gm.member_id", group);
    }

    // ---------------------------------------------------------------------------------------------------------------------------- users

    /** A fields change for a person: a key present with a null value clears it (where it may be cleared). Keys: externalId, userName, displayName, email, active. */
    public UserRow createUser(String by, String externalId, String userName, String displayName, String email, boolean active) {
        String name = text(userName, "userName", true);
        String shown = displayName == null || displayName.isBlank() ? name : text(displayName, "displayName", true);
        String id = "scim-" + UUID.randomUUID();
        return write(by, "scim.user.create", id, c -> {
            exec(c, "INSERT INTO principals (principal_id, kind, display_name, external_id, active, deactivated_at, user_name, email, scim_version, provisioned_by) "
                    + "VALUES (?, 'USER', ?, ?, ?, CASE WHEN ? THEN NULL ELSE now() END, ?, ?, 1, ?)", id, shown, blank(externalId, "externalId"), active, active,
                    name, blank(email, "email"), by);
            audit(c, by, "scim.user.create", id, "ALLOWED", "created " + name + (active ? "" : " (inactive)"));
            return user(c, id).orElseThrow();
        });
    }

    public UserRow updateUser(String by, String id, Map<String, Object> fields) {
        return write(by, "scim.user.update", id, c -> {
            UserRow old = lockedUser(c, id);
            for (var e : fields.entrySet()) {
                switch (e.getKey()) {
                    case "userName" -> exec(c, "UPDATE principals SET user_name = ? WHERE principal_id = ?", text((String) e.getValue(), "userName", true), id);
                    case "displayName" -> exec(c, "UPDATE principals SET display_name = ? WHERE principal_id = ?", text((String) e.getValue(), "displayName", true), id);
                    case "externalId" -> exec(c, "UPDATE principals SET external_id = ? WHERE principal_id = ?", blank((String) e.getValue(), "externalId"), id);
                    case "email" -> exec(c, "UPDATE principals SET email = ? WHERE principal_id = ?", blank((String) e.getValue(), "email"), id);
                    case "active" -> {
                        if (!(e.getValue() instanceof Boolean b)) {
                            throw new Refusal(400, "invalidValue", "active is true or false");
                        }
                        if (!b && old.active()) {
                            leave(c, by, id, false);
                        } else if (b && !old.active()) {
                            // reactivation restores nothing: memberships, roles, ACL lines and keys stay ended
                            exec(c, "UPDATE principals SET active = TRUE, deactivated_at = NULL WHERE principal_id = ?", id);
                            audit(c, by, "scim.user.reactivate", id, "ALLOWED", "reactivated; nothing restored");
                            bump(c);
                        }
                    }
                    default -> throw new Refusal(400, "invalidPath", "cannot change " + e.getKey());
                }
            }
            exec(c, "UPDATE principals SET scim_version = scim_version + 1, provisioned_by = ? WHERE principal_id = ?", by, id);
            audit(c, by, "scim.user.update", id, "ALLOWED", "changed " + String.join(",", fields.keySet()));
            return user(c, id).orElseThrow();
        });
    }

    /** DELETE is soft: the person leaves (see {@link #leave}); the row stays for the audit trail and to forbid a second person taking the name. */
    public void deleteUser(String by, String id) {
        write(by, "scim.user.delete", id, c -> {
            lockedUser(c, id);
            leave(c, by, id, false);
            exec(c, "UPDATE principals SET scim_version = scim_version + 1, provisioned_by = ? WHERE principal_id = ?", by, id);
            return null;
        });
    }

    // --------------------------------------------------------------------------------------------------------------------------- leaver

    /**
     * A person (or a deleted group) leaves, in this transaction: deactivated; sessions ended; keys revoked; memberships, direct roles and
     * direct ACL lines ended bitemporally (a row ending now, the earlier record kept, so an as-of question about the past still sees the
     * access); agents they sponsor suspended ({@code principals.sponsor}; for an agent made before sponsors were recorded, one holding a key
     * they issued); every change still waiting for a second person that they proposed or would have received withdrawn, so nobody can
     * approve a leaver into a right afterwards; the access caches bumped.
     */
    private void leave(Connection c, String by, String id, boolean group) throws SQLException {
        exec(c, "UPDATE principals SET active = FALSE, deactivated_at = COALESCE(deactivated_at, now())"
                + (group ? ", external_id = NULL" : "") + " WHERE principal_id = ?", id);
        int sessions = exec(c, "UPDATE auth_sessions SET ended_at = now() WHERE principal_id = ? AND ended_at IS NULL", id);
        int keys = exec(c, "UPDATE access_keys SET revoked_at = now(), revoked_by = ? WHERE principal_id = ? AND revoked_at IS NULL", by, id);
        // memberships, both ways (a person's; a group's members). tx_from is staggered so two rows of one pair do not collide on the key
        int memberships = exec(c, "WITH old AS (UPDATE group_members SET tx_to = now() WHERE (member_id = ? OR group_id = ?) AND tx_to IS NULL "
                + "AND (valid_to IS NULL OR valid_to > now()) AND valid_from < now() RETURNING *) INSERT INTO group_members (group_id, member_id, valid_from, "
                + "valid_to, source, tx_from) SELECT group_id, member_id, valid_from, now(), source, now() + (row_number() OVER ()) * interval '1 microsecond' "
                + "FROM old", id, id);
        memberships += exec(c, "UPDATE group_members SET tx_to = now() WHERE (member_id = ? OR group_id = ?) AND tx_to IS NULL AND valid_from >= now() "
                + "AND tx_from < now()", id, id);
        int roles = exec(c, "WITH old AS (UPDATE role_assignments SET tx_to = now() WHERE principal_id = ? AND tx_to IS NULL "
                + "AND (valid_to IS NULL OR valid_to > now()) AND valid_from < now() RETURNING *) INSERT INTO role_assignments (principal_id, role_id, scope_path, "
                + "valid_from, valid_to, granted_by, change_id) SELECT principal_id, role_id, scope_path, valid_from, now(), ?, change_id FROM old", id, by);
        roles += exec(c, "UPDATE role_assignments SET tx_to = now() WHERE principal_id = ? AND tx_to IS NULL AND valid_from >= now() AND tx_from < now()", id);
        int acl = exec(c, "WITH old AS (UPDATE library_acl_history SET tx_to = now() WHERE principal_id = ? AND tx_to IS NULL "
                + "AND (valid_to IS NULL OR valid_to > now()) AND valid_from < now() RETURNING *) INSERT INTO library_acl_history (node_id, principal_id, "
                + "permission, effect, purpose, valid_from, valid_to, granted_by, reason) SELECT node_id, principal_id, permission, effect, purpose, valid_from, "
                + "now(), ?, 'SCIM: left' FROM old", id, by);
        acl += exec(c, "UPDATE library_acl_history SET tx_to = now() WHERE principal_id = ? AND tx_to IS NULL AND valid_from >= now() AND tx_from < now()", id);
        List<String> agents = group ? List.of() : strings(c, "SELECT p.principal_id FROM principals p WHERE p.kind = 'AGENT' AND p.active AND (p.sponsor = ? "
                + "OR (p.sponsor IS NULL AND EXISTS (SELECT 1 FROM access_keys k WHERE k.principal_id = p.principal_id AND k.created_by = ?))) ORDER BY 1", id, id);
        for (String agent : agents) {
            exec(c, "UPDATE principals SET active = FALSE, deactivated_at = now() WHERE principal_id = ?", agent);
            exec(c, "UPDATE auth_sessions SET ended_at = now() WHERE principal_id = ? AND ended_at IS NULL", agent);
        }
        List<String> withdrawn = strings(c, "UPDATE admin_changes SET state = 'WITHDRAWN', decided_at = now(), decision_note = 'the person left' "
                + "WHERE state = 'PROPOSED' AND (proposed_by = ? OR payload->>'principal' = ? OR payload->>'member' = ? OR payload->>'group' = ?) "
                + "RETURNING change_id::text", id, id, id, id);
        bump(c);
        audit(c, by, group ? "scim.group.delete" : "scim.user.leave", id, "ALLOWED", "sessions ended " + sessions + ", keys revoked " + keys
                + ", memberships ended " + memberships + ", roles ended " + roles + ", ACL lines ended " + acl + ", agents suspended " + agents
                + ", changes withdrawn " + withdrawn);
    }

    // --------------------------------------------------------------------------------------------------------------------------- groups

    public GroupResult createGroup(String by, String externalId, String displayName, List<String> members) {
        String name = text(displayName, "displayName", true);
        String id = "scim-" + UUID.randomUUID();
        return write(by, "scim.group.create", id, c -> {
            exec(c, "INSERT INTO principals (principal_id, kind, display_name, external_id, scim_version, provisioned_by) VALUES (?, 'GROUP', ?, ?, 1, ?)",
                    id, name, blank(externalId, "externalId"), by);
            List<UUID> pending = new ArrayList<>();
            for (String m : new LinkedHashSet<>(members)) {
                addMember(c, by, id, m, pending);
            }
            audit(c, by, "scim.group.create", id, "ALLOWED", "created " + name);
            return new GroupResult(group(c, id).orElseThrow(), pending);
        });
    }

    /** Changes a group: its names, then member operations in order. Adding into a group that holds a PLATFORM role is proposed, not applied. */
    public GroupResult updateGroup(String by, String id, Map<String, Object> fields, List<MemberOp> ops) {
        return write(by, "scim.group.update", id, c -> {
            lockedGroup(c, id);
            for (var e : fields.entrySet()) {
                switch (e.getKey()) {
                    case "displayName" -> exec(c, "UPDATE principals SET display_name = ? WHERE principal_id = ?", text((String) e.getValue(), "displayName", true), id);
                    case "externalId" -> exec(c, "UPDATE principals SET external_id = ? WHERE principal_id = ?", blank((String) e.getValue(), "externalId"), id);
                    default -> throw new Refusal(400, "invalidPath", "cannot change " + e.getKey());
                }
            }
            List<UUID> pending = new ArrayList<>();
            for (MemberOp op : ops) {
                switch (op.kind()) {
                    case "add" -> op.ids().forEach(m -> addMember(c, by, id, m, pending));
                    case "remove" -> op.ids().forEach(m -> removeMember(c, id, m));
                    case "replace" -> {
                        Set<String> want = new LinkedHashSet<>(op.ids());
                        for (String m : scimMembers(c, id)) {
                            if (!want.contains(m)) {
                                removeMember(c, id, m);
                            }
                        }
                        want.forEach(m -> addMember(c, by, id, m, pending));
                    }
                    default -> throw new Refusal(400, "invalidSyntax", "unknown member operation");
                }
            }
            exec(c, "UPDATE principals SET scim_version = scim_version + 1, provisioned_by = ? WHERE principal_id = ?", by, id);
            audit(c, by, "scim.group.update", id, "ALLOWED", "changed " + String.join(",", fields.keySet()) + " members ops " + ops.size()
                    + (pending.isEmpty() ? "" : "; held for approval " + pending));
            return new GroupResult(group(c, id).orElseThrow(), pending);
        });
    }

    public void deleteGroup(String by, String id) {
        write(by, "scim.group.delete", id, c -> {
            lockedGroup(c, id);
            leave(c, by, id, true);
            exec(c, "UPDATE principals SET scim_version = scim_version + 1, provisioned_by = ? WHERE principal_id = ?", by, id);
            return null;
        });
    }

    private void addMember(Connection c, String by, String group, String member, List<UUID> pending) {
        try {
            if (member == null || member.isBlank() || member.length() > 128 || user(c, member).filter(UserRow::active).isEmpty()) {
                throw new Refusal(400, "invalidValue", "a member is the id of an active person SCIM provisioned");
            }
            if (scimMembers(c, group).contains(member)) {
                return;
            }
            if (holdsPlatformRole(c, group)) {
                // SCIM never grants rights: joining a group with a platform role is a right, so a second person decides
                Optional<UUID> open = one(c, "SELECT change_id FROM admin_changes WHERE kind = 'scim.member.add' AND state = 'PROPOSED' "
                        + "AND payload->>'group' = ? AND payload->>'member' = ?", group, member).map(UUID::fromString);
                pending.add(open.isPresent() ? open.get() : UUID.fromString(one(c, "INSERT INTO admin_changes (kind, payload, proposed_by, reason) VALUES "
                        + "('scim.member.add', jsonb_build_object('group', ?::text, 'member', ?::text), ?, 'SCIM: membership of a group that holds a platform role') "
                        + "RETURNING change_id::text", group, member, by).orElseThrow()));
                return;
            }
            exec(c, "INSERT INTO group_members (group_id, member_id, valid_from, source) VALUES (?, ?, now(), 'SCIM')", group, member);
            bump(c);
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private void removeMember(Connection c, String group, String member) {
        try {
            // only what SCIM gave: a membership an administrator made by hand is not the IdP's to end
            exec(c, "WITH old AS (UPDATE group_members SET tx_to = now() WHERE group_id = ? AND member_id = ? AND source = 'SCIM' AND tx_to IS NULL "
                    + "AND valid_to IS NULL AND valid_from < now() RETURNING *) INSERT INTO group_members (group_id, member_id, valid_from, valid_to, source) "
                    + "SELECT group_id, member_id, valid_from, now(), source FROM old", group, member);
            bump(c);
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** Whether the group, or any group it sits inside, holds a PLATFORM role (now or later). */
    private boolean holdsPlatformRole(Connection c, String group) throws SQLException {
        return one(c, "WITH RECURSIVE up(id, depth) AS (SELECT ?::text, 0 UNION SELECT gm.group_id, up.depth + 1 FROM group_members gm JOIN up ON gm.member_id = up.id "
                + "WHERE gm.tx_to IS NULL AND (gm.valid_to IS NULL OR gm.valid_to > now()) AND up.depth < " + PgAccessControl.MAX_GROUP_DEPTH + ") "
                + "SELECT 1 FROM role_assignments ra JOIN roles r ON r.role_id = ra.role_id WHERE r.level = 'PLATFORM' AND ra.tx_to IS NULL "
                + "AND (ra.valid_to IS NULL OR ra.valid_to > now()) AND ra.principal_id IN (SELECT id FROM up) LIMIT 1", group).isPresent();
    }

    // -------------------------------------------------------------------------------------------------------------------------- approval

    /** Membership changes waiting for a second person. */
    public List<Pending> pending() {
        return tx(c -> {
            List<Pending> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT change_id, payload->>'group', payload->>'member', proposed_at FROM admin_changes "
                    + "WHERE kind = 'scim.member.add' AND state = 'PROPOSED' ORDER BY proposed_at")) {
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Pending((UUID) rs.getObject(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant()));
                    }
                }
            }
            return out;
        });
    }

    /** A second person approves (or rejects) a held membership; the approver may not be the person joining. */
    public void decide(UUID changeId, String approver, boolean approve) {
        write(approver, approve ? "scim.member.approve" : "scim.member.reject", changeId.toString(), c -> {
            String group, member;
            try (PreparedStatement ps = c.prepareStatement("SELECT payload->>'group', payload->>'member' FROM admin_changes WHERE change_id = ? "
                    + "AND kind = 'scim.member.add' AND state = 'PROPOSED' FOR UPDATE")) {
                bind(ps, changeId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new Refusal(404, null, "there is no held membership " + changeId);
                    }
                    group = rs.getString(1);
                    member = rs.getString(2);
                }
            }
            if (PgPeople.samePerson(c, approver, member)) {
                throw new Refusal(403, null, "four eyes: the person joining, or an agent of theirs, may not approve it");
            }
            if (approve) {
                lockedGroup(c, group);
                if (user(c, member).filter(UserRow::active).isEmpty()) {
                    throw new Refusal(409, null, "the person is no longer active");
                }
                if (!scimMembers(c, group).contains(member)) {
                    exec(c, "INSERT INTO group_members (group_id, member_id, valid_from, source) VALUES (?, ?, now(), 'SCIM')", group, member);
                    bump(c);
                }
            }
            exec(c, "UPDATE admin_changes SET state = ?, decided_by = ?, decided_at = now(), applied_at = CASE WHEN ? THEN now() END WHERE change_id = ?",
                    approve ? "APPLIED" : "REJECTED", approver, approve, changeId);
            audit(c, approver, approve ? "scim.member.approve" : "scim.member.reject", group + " <- " + member, "ALLOWED", "SCIM membership change");
            return null;
        });
    }

    // ------------------------------------------------------------------------------------------------------------------------- plumbing

    private UserRow lockedUser(Connection c, String id) throws SQLException {
        one(c, "SELECT principal_id FROM principals WHERE principal_id = ? AND kind = 'USER' AND provisioned_by IS NOT NULL FOR UPDATE", id)
                .orElseThrow(() -> new Refusal(404, null, "there is no such user"));
        return user(c, id).orElseThrow();
    }

    private GroupRow lockedGroup(Connection c, String id) throws SQLException {
        one(c, "SELECT principal_id FROM principals WHERE principal_id = ? AND kind = 'GROUP' AND provisioned_by IS NOT NULL AND active FOR UPDATE", id)
                .orElseThrow(() -> new Refusal(404, null, "there is no such group"));
        return group(c, id).orElseThrow();
    }

    private static String text(String v, String name, boolean required) {
        if (v == null || v.isBlank()) {
            if (required) {
                throw new Refusal(400, "invalidValue", name + " is required");
            }
            return null;
        }
        String s = v.strip();
        if (s.length() > MAX_TEXT || s.chars().anyMatch(Character::isISOControl)) {
            throw new Refusal(400, "invalidValue", name + " is up to " + MAX_TEXT + " characters, no control characters");
        }
        return s;
    }

    private static String blank(String v, String name) {
        return text(v, name, false);
    }

    private static void bump(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT bump_epoch('acl'), bump_epoch('library-card-scope')")) {
            ps.execute();
        }
    }

    /** One transaction with its audit line; a refusal is audited DENIED and a fault FAILED, after the change has rolled back. */
    private <T> T write(String by, String action, String target, Work<T> work) {
        try {
            return tx(work);
        } catch (Refusal e) {
            audit(by, action, target, "DENIED", e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            audit(by, action, target, "FAILED", "the change did not complete");
            throw e;
        }
    }

    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T tx(Work<T> work) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                T out = work.run(c);
                c.commit();
                return out;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            if ("23505".equals(e.getSQLState())) {
                String m = String.valueOf(e.getMessage());
                throw new Refusal(409, "uniqueness", m.contains("user_name") ? "that userName is taken" : m.contains("external_id") ? "that externalId is taken"
                        : "that value is taken");
            }
            if ("23514".equals(e.getSQLState()) || "22001".equals(e.getSQLState())) {
                throw new Refusal(400, "invalidValue", "a value is not allowed");
            }
            throw new IllegalStateException("SCIM storage failed: " + e.getMessage(), e);
        }
    }

    private static int exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        }
    }

    private static Optional<String> one(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        }
    }

    private static long scalar(Connection c, String sql, Object... args) throws SQLException {
        return Long.parseLong(one(c, sql, args).orElse("0"));
    }

    private static List<String> strings(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
                return out;
            }
        }
    }
}
