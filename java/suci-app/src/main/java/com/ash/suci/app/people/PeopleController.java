// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.people;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.app.changes.AdminChangesController;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgPeople;
import com.ash.suci.persistence.PgStacks;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * People, groups and agents (F-ADM; Sprint 5's management API): who exists, add, deactivate and reactivate, group membership, and access
 * keys. Managing a principal needs role.assign over the installation, or over the principal's own Library; seeing the list needs
 * role.assign somewhere, or audit.read. Nobody deactivates themselves. Roles are granted through {@code /api/v1/admin/roles}.
 */
@RestController
public class PeopleController {

    static final int MAX_KEY_DAYS = 365;
    static final int MAX_OWN_KEY_DAYS = 90;
    private final PgPeople people;
    private final AccessControl access;
    private final PgStacks stacks;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final PgAdminChanges changes;
    private final DataSource ds;

    public PeopleController(PgPeople people, AccessControl access, PgStacks stacks, Authority authority, Entitlements entitlements, PgAudit audit,
            PgAdminChanges changes, DataSource ds) {
        this.changes = changes;
        this.ds = ds;
        this.people = people;
        this.access = access;
        this.stacks = stacks;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
    }

    @GetMapping("/api/v1/admin/people")
    public List<Map<String, Object>> list(@RequestParam(name = "q", required = false) String q, @RequestParam(name = "kind", required = false) String kind,
            @RequestParam(name = "limit", defaultValue = "100") int limit, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        requireSeer(who);
        return people.list(q, kind == null || kind.isBlank() ? null : kind(kind).name(), Math.max(1, Math.min(limit, 500))).stream().map(PeopleController::view).toList();
    }

    @GetMapping("/api/v1/admin/people/{id}")
    public Map<String, Object> one(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (!who.equals(id)) {
            requireSeer(who);                                  // one's own record (groups, roles, keys) needs no role
        }
        PgPeople.Person person = person(id);
        Map<String, Object> out = view(person);
        out.put("groups", people.groups(id));
        if ("GROUP".equals(person.kind())) {
            out.put("members", people.members(id));
        }
        out.put("roles", people.assignments(id).stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("assignmentId", a.id());
            m.put("role", a.role());
            m.put("scope", a.scope());
            m.put("validFrom", a.validFrom());
            m.put("validTo", a.validTo());
            m.put("grantedBy", a.grantedBy());
            return m;
        }).toList());
        if ("AGENT".equals(person.kind()) || who.equals(id)) {
            out.put("keys", people.keys(id).stream().map(PeopleController::key).toList());
        }
        return out;
    }

    public record NewPrincipal(String id, String kind, String name, String library) {
    }

    @PostMapping("/api/v1/admin/people")
    public ResponseEntity<Map<String, Object>> add(@RequestBody NewPrincipal req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (req.id() == null || !req.id().matches("[A-Za-z0-9][A-Za-z0-9._@-]{1,127}")) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "an id is 2 to 128 letters, digits, '.', '_', '@' or '-', starting with a letter or digit");
        }
        PrincipalKind kind = kind(req.kind());
        if (kind == PrincipalKind.SERVICE) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "services are set up with the installation, not here");
        }
        if (req.name() == null || req.name().isBlank() || req.name().length() > 200) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "give a display name (up to 200 characters)");
        }
        CallNumber library = library(req.library());
        authority.require(who, "role.assign", library);
        if (people.person(req.id()).isPresent()) {
            throw new SuciException(ErrorCode.CONFLICT, "there is a principal " + req.id() + " already");
        }
        // an agent is answerable to the person who made it: its sponsor, recorded with it
        String sponsor = kind == PrincipalKind.AGENT ? who : null;
        if (!people.add(req.id(), kind.name(), req.name().strip(), library == null ? null : library.toString(), sponsor)) {
            throw new SuciException(ErrorCode.CONFLICT, "there is a principal " + req.id() + " already");
        }
        audit.record(who, "principal.add", kind + " " + req.id() + (library == null ? "" : " in " + library)
                + (sponsor == null ? "" : " sponsored by " + sponsor), "ALLOWED", false);
        return ResponseEntity.status(HttpStatus.CREATED).body(view(person(req.id())));
    }

    @PostMapping("/api/v1/admin/people/{id}/deactivate")
    public Map<String, Object> deactivate(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return setActive(id, false, p);
    }

    @PostMapping("/api/v1/admin/people/{id}/activate")
    public Map<String, Object> activate(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return setActive(id, true, p);
    }

    private Map<String, Object> setActive(String id, boolean active, Principal p) {
        String who = entitlements.requireUser(p);
        PgPeople.Person person = person(id);
        requireManager(who, person);
        if (who.equals(id)) {
            throw new SuciException(ErrorCode.FORBIDDEN, "nobody " + (active ? "reactivates" : "deactivates") + " themselves");
        }
        people.setActive(id, active);
        audit.record(who, active ? "principal.activate" : "principal.deactivate", id, "ALLOWED", false);
        return view(person(id));
    }

    public record Member(String member) {
    }

    /**
     * Adds a member at once (200) to a group that reaches no role. Into a group that holds a role, itself or through a group it is in,
     * membership is a grant: it is proposed as a {@code group.member.add} change (202) that a second person approves, so nobody gains a
     * role alone by joining a group, themselves or anyone else. A group that is itself waiting to join another group (or is inside one
     * that is) is treated the same way, since its members would gain that group's roles at approval. The check and the write share one
     * transaction holding the group's row lock, which a role assignment also takes.
     */
    @PostMapping("/api/v1/admin/people/{group}/members")
    public ResponseEntity<Map<String, Object>> addMember(@PathVariable("group") String group, @RequestBody Member req,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        PgPeople.Person g = group(group);
        requireManager(who, g);
        PgPeople.Person m = person(req.member() == null ? "" : req.member());
        if (people.members(group).contains(m.id())) {
            throw new SuciException(ErrorCode.CONFLICT, m.id() + " is in " + group + " already");
        }
        CallNumber scope = null;
        boolean propose;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                // the group and every group it is in, locked as a role assignment locks its principal: a role granted to any of them
                // while this runs waits for it, so "reaches no role" still holds when the member is written
                lockUpwards(c, group);
                propose = !GroupMemberAddChange.rolesReached(c, group).isEmpty() || GroupMemberAddChange.pendingAsMember(c, group);
                if (propose) {
                    CallNumber library = g.library() == null ? null : CallNumber.parse(g.library());
                    scope = library != null && !GroupMemberAddChange.rolesReached(c, group).isEmpty()
                            && GroupMemberAddChange.allWithin(c, group, library) ? library : null;
                } else {
                    joinAtOnce(c, group, m.id());
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the group's roles could not be read", e);
        }
        if (propose) {
            String payload = GroupMemberAddChange.payload(group, m.id(), scope);
            UUID id = AdminChangesController.call(() -> changes.propose(GroupMemberAddChange.KIND, payload,
                    "membership of a group that holds a role", who));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("changeId", id);
            out.put("kind", GroupMemberAddChange.KIND);
            out.put("state", "PROPOSED");
            out.put("note", group + " holds a role, or is waiting to join a group, so a second person approves this membership");
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
        }
        audit.record(who, "group.add", m.id() + " to " + group, "ALLOWED", false);
        return ResponseEntity.ok(one(group, p));
    }

    private static void lockUpwards(Connection c, String group) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(GroupMemberAddChange.UPWARDS + "SELECT principal_id FROM principals WHERE principal_id IN "
                + "(SELECT id FROM up) ORDER BY principal_id FOR UPDATE")) {
            ps.setString(1, group);
            ps.executeQuery().close();
        }
    }

    /** The membership, written in the transaction that found the group reaches no role (so no role can arrive in between). */
    private static void joinAtOnce(Connection c, String group, String member) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM principals WHERE principal_id = ? AND kind = 'GROUP' AND active")) {
            ps.setString(1, group);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SuciException(ErrorCode.CONFLICT, group + " is no longer an active group");
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM principals WHERE principal_id = ? AND active")) {
            ps.setString(1, member);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SuciException(ErrorCode.CONFLICT, member + " is not active");
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement(GroupMemberAddChange.UPWARDS + "SELECT 1 FROM up WHERE id = ?")) {
            ps.setString(1, group);
            ps.setString(2, member);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw new SuciException(ErrorCode.CONFLICT, group + " is already inside " + member + ", so adding it would make a cycle");
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO group_members (group_id, member_id, valid_from, source) "
                + "SELECT ?, ?, now(), 'MANUAL' WHERE NOT EXISTS (SELECT 1 FROM group_members WHERE group_id = ? AND member_id = ? AND tx_to IS NULL "
                + "AND valid_from <= now() AND (valid_to IS NULL OR valid_to > now()))")) {
            ps.setString(1, group);
            ps.setString(2, member);
            ps.setString(3, group);
            ps.setString(4, member);
            if (ps.executeUpdate() != 1) {
                throw new SuciException(ErrorCode.CONFLICT, member + " is in " + group + " already");
            }
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT bump_epoch('acl'), bump_epoch('library-card-scope')")) {
            ps.execute();
        }
    }

    @DeleteMapping("/api/v1/admin/people/{group}/members/{member}")
    public Map<String, Object> removeMember(@PathVariable("group") String group, @PathVariable("member") String member,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        requireManager(who, group(group));
        if (!people.members(group).contains(member)) {
            throw new SuciException(ErrorCode.NOT_FOUND, member + " is not in " + group);
        }
        access.endMembership(group, member, Instant.now());
        audit.record(who, "group.remove", member + " from " + group, "ALLOWED", false);
        return one(group, p);
    }

    public record NewKey(String label, Integer days) {
    }

    /** An access key: an administrator issues one to an agent; a person issues their own (for the CLI). The secret is shown once. */
    @PostMapping("/api/v1/admin/people/{id}/keys")
    public ResponseEntity<Map<String, Object>> issue(@PathVariable("id") String id, @RequestBody NewKey req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        PgPeople.Person person = person(id);
        boolean own = who.equals(id);
        if (!own) {
            if (!"AGENT".equals(person.kind())) {
                throw new SuciException(ErrorCode.FORBIDDEN, "keys are issued to agents; a person issues their own");
            }
            requireManager(who, person);
        }
        if (!person.active()) {
            throw new SuciException(ErrorCode.CONFLICT, id + " is deactivated");
        }
        int max = own ? MAX_OWN_KEY_DAYS : MAX_KEY_DAYS;
        int days = req.days() == null ? (own ? 30 : 90) : req.days();
        if (days < 1 || days > max) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "a key lasts 1 to " + max + " days");
        }
        String label = req.label() == null || req.label().isBlank() ? (own ? "personal key" : "agent key") : req.label().strip();
        if (label.length() > 100) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "a label is up to 100 characters");
        }
        PgPeople.Issued issued = people.issueKey(id, label, days, who);
        audit.record(who, "key.issue", issued.key().keyId() + " for " + id + " (" + days + " days)", "ALLOWED", false);
        Map<String, Object> out = key(issued.key());
        out.put("token", issued.token());
        out.put("note", "This is the only time the key is shown. Keep it as a secret; revoke it if it may have leaked.");
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    @PostMapping("/api/v1/admin/people/{id}/keys/{key}/revoke")
    public Map<String, Object> revoke(@PathVariable("id") String id, @PathVariable("key") String keyId, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        PgPeople.Person person = person(id);
        if (!who.equals(id)) {
            requireManager(who, person);
        }
        PgPeople.Key k = people.key(keyId).filter(x -> x.principal().equals(id)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "there is no such key"));
        if (k.revokedAt() == null) {
            people.revokeKey(keyId, who);
            audit.record(who, "key.revoke", keyId + " of " + id, "ALLOWED", false);
        }
        return key(people.key(keyId).orElseThrow());
    }

    /** May see the list of people: role.assign somewhere (to find whom to grant), or audit.read. */
    private void requireSeer(String who) {
        if (!authority.power(who, "role.assign") && !authority.power(who, "audit.read")) {
            throw new SuciException(ErrorCode.FORBIDDEN, "this needs role.assign or audit.read");
        }
    }

    /** May manage this principal: role.assign over the installation, or over the principal's Library. */
    private void requireManager(String who, PgPeople.Person person) {
        if (authority.holds(who, "role.assign", null)) {
            return;
        }
        if (person.library() != null && authority.holds(who, "role.assign", CallNumber.parse(person.library()))) {
            return;
        }
        throw new SuciException(ErrorCode.FORBIDDEN, "managing " + person.id() + " needs role.assign over "
                + (person.library() == null ? "the installation" : person.library()));
    }

    private PgPeople.Person person(String id) {
        return people.person(id).filter(x -> !"SERVICE".equals(x.kind()))
                .orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "there is no principal " + id));
    }

    private PgPeople.Person group(String id) {
        PgPeople.Person g = person(id);
        if (!"GROUP".equals(g.kind())) {
            throw new SuciException(ErrorCode.BAD_REQUEST, id + " is not a group");
        }
        return g;
    }

    private CallNumber library(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        CallNumber cn;
        try {
            cn = CallNumber.parse(text.strip());
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "library is a Library's Call Number, such as o=Bank");
        }
        if (cn.depth() != 1 || stacks.node(cn).isEmpty()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "there is no Library " + cn);
        }
        return cn;
    }

    private static PrincipalKind kind(String text) {
        try {
            return PrincipalKind.valueOf(text == null ? "" : text.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "kind is USER, GROUP or AGENT");
        }
    }

    static Map<String, Object> view(PgPeople.Person p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.id());
        m.put("kind", p.kind());
        m.put("name", p.name());
        m.put("library", p.library());
        m.put("active", p.active());
        m.put("createdAt", p.createdAt());
        m.put("deactivatedAt", p.deactivatedAt());
        m.put("lastSignIn", p.lastSignIn());
        return m;
    }

    static Map<String, Object> key(PgPeople.Key k) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("keyId", k.keyId());
        m.put("principal", k.principal());
        m.put("label", k.label());
        m.put("createdBy", k.createdBy());
        m.put("createdAt", k.createdAt());
        m.put("expiresAt", k.expiresAt());
        m.put("revokedAt", k.revokedAt());
        m.put("revokedBy", k.revokedBy());
        m.put("lastUsedAt", k.lastUsedAt());
        m.put("usable", k.usable(Instant.now()));
        return m;
    }
}
