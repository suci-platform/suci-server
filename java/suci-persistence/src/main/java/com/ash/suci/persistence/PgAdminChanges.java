// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;
import static com.ash.suci.persistence.PgAccessControl.instant;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * Maker-checker, generalised (Sprint 9): one store for every administrative change that grants or widens access, whatever its kind. A
 * {@link ChangeHandler} bean says what its kind means; this class keeps the rules that hold for all of them.
 *
 * <ul>
 *   <li>A change is proposed with where it applies, whom it concerns, what it does and a hash of the state it alters (its basis).</li>
 *   <li>Its approver holds change.approve over a node covering the change's scope, and is not the proposer, not the subject, not an agent of
 *       either nor sponsored by either ({@code same_person}), and not a member of the subject when the subject is a group. All of that is
 *       checked again inside the transaction that applies the change, holding the change {@code FOR UPDATE}.</li>
 *   <li>At apply the basis is computed again: if it differs, the world moved since the proposal and the change fails as STALE rather than
 *       being applied over something its approver never saw.</li>
 *   <li>Approving applies at once, in one transaction: the change is APPROVED (decided) first, then applied, then APPLIED, so a row that
 *       names its change sees it approved; a change that cannot be applied is rolled back to the proposal and recorded FAILED with one
 *       sentence why.</li>
 *   <li>A change waits at most 7 days, then expires. Its proposer may withdraw it while it waits.</li>
 *   <li>A change is visible only to its proposer and to those who could approve it; to anyone else it does not exist.</li>
 *   <li>Every transition, and every refusal of one, is in the audit log: ALLOWED, DENIED or FAILED.</li>
 * </ul>
 *
 * <p>{@code strict = false} is the development switch ({@code suci.admin.maker-checker.enabled=false}): change.approve held anywhere is
 * enough, as before Sprint 9. Every other rule still holds.
 */
public final class PgAdminChanges {

    private static final Logger LOG = Logger.getLogger(PgAdminChanges.class.getName());

    public static final Set<String> STATES = Set.of("PROPOSED", "APPROVED", "REJECTED", "APPLIED", "EXPIRED", "WITHDRAWN", "FAILED");
    static final int MIN_REASON = 10;
    static final int MAX_TEXT = 2000;
    static final int LIST_LIMIT = 500;

    /** A change as its viewer may see it. {@code scope} is a Call Number, null for the whole installation. */
    public record Change(UUID changeId, String kind, String state, String summary, String proposer, String subject, String scope,
            Instant proposedAt, Instant expiresAt, String decidedBy, Instant decidedAt, String decisionNote, String reason, String failure,
            String diffJson) {
    }

    /** What the viewer may do with it now. */
    public record You(boolean approve, boolean reject, boolean withdraw) {
        static final You NOTHING = new You(false, false, false);
    }

    public record Viewed(Change change, You you) {
    }

    /** A refusal for the caller, with its HTTP status; {@code stale} marks a changed basis (409 STALE). */
    public static final class Refusal extends RuntimeException {
        private final int status;
        private final boolean stale;

        public Refusal(int status, String message) {
            this(status, message, false);
        }

        Refusal(int status, String message, boolean stale) {
            super(message);
            this.status = status;
            this.stale = stale;
        }

        public int status() {
            return status;
        }

        public boolean stale() {
            return stale;
        }
    }

    private final DataSource ds;
    private final Map<String, ChangeHandler> handlers = new TreeMap<>();
    private final String nodeId;
    private final boolean strict;

    public PgAdminChanges(DataSource ds, Collection<? extends ChangeHandler> handlers, String nodeId, boolean strict) {
        this.ds = ds;
        this.nodeId = nodeId;
        this.strict = strict;
        for (ChangeHandler h : handlers) {
            if (this.handlers.put(h.kind(), h) != null) {
                throw new IllegalStateException("two handlers for the change kind " + h.kind());
            }
        }
    }

    /** Whether maker-checker is on (the production setting): every grant waits for a second person who covers its scope. */
    public boolean enabled() {
        return strict;
    }

    public Set<String> kinds() {
        return handlers.keySet();
    }

    /** Whether two principals are one person for four eyes (a person, their agents and those they sponsor). */
    public boolean samePerson(String a, String b) {
        return tx(c -> PgPeople.samePerson(c, a, b));
    }

    // ----------------------------------------------------------------------------------------------------------------------- proposing

    /** Proposes a change in its own transaction, audited; refused (400 or 404) when the handler cannot read or describe the payload. */
    public UUID propose(String kind, String payloadJson, String reason, String by) {
        return act("change.propose", kind, by, c -> propose(c, kind, payloadJson, reason, by));
    }

    /** Proposes a change in the caller's transaction, with its audit line in that transaction too. */
    public UUID propose(Connection c, String kind, String payloadJson, String reason, String by) throws SQLException {
        ChangeHandler h = handlers.get(kind);
        if (h == null) {
            throw new Refusal(400, "there is no change kind " + kind);
        }
        UUID id;
        try {
            if (h.proposePermission() != null) {
                CallNumber scope = h.scope(canonical(c, payloadJson));
                if (!holdsWithPeopleBehind(c, by, h.proposePermission(), scope == null ? "" : scope.ltree())) {
                    throw new Refusal(403, "proposing this change needs " + h.proposePermission() + " over "
                            + (scope == null ? "the whole installation" : scope.toString()));
                }
            }
            id = record(c, h, payloadJson, reason, by);
        } catch (IllegalArgumentException e) {
            String m = String.valueOf(e.getMessage());
            throw new Refusal(m.startsWith("there is no") ? 404 : 400, m);
        } catch (IllegalStateException e) {
            throw new Refusal(409, String.valueOf(e.getMessage()));
        }
        audit(c, by, "change.propose", id.toString(), "ALLOWED", kind, null);
        return id;
    }

    /**
     * Records a proposal in {@code c}'s transaction, with everything the approver is shown and checked against. Used by this class and by
     * the stores that proposed changes before Sprint 9 (roles, settings, SCIM), so every proposal carries its scope, subject and basis.
     */
    static UUID record(Connection c, ChangeHandler h, String payloadJson, String reason, String by) throws SQLException {
        String payload = canonical(c, payloadJson);
        CallNumber scope = h.scope(payload);
        if (scope != null) {
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM library_nodes WHERE ltree_path = ?::ltree")) {
                bind(ps, scope.ltree());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalArgumentException("there is no node " + scope);
                    }
                }
            }
        }
        String subject = h.subject(payload).orElse(null);
        ChangeHandler.Description d = h.describe(c, payload);
        String basis = h.basis(c, payload);
        String why = reason == null || reason.isBlank() ? "(no reason given)" : reason.strip();
        if (why.length() > MAX_TEXT) {
            throw new IllegalArgumentException("a reason is at most " + MAX_TEXT + " characters");
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO admin_changes (kind, payload, proposed_by, reason, scope_path, subject_principal, summary, "
                + "diff, basis_sha256) VALUES (?, ?::jsonb, ?, ?, ?::ltree, ?, ?, ?::jsonb, ?) RETURNING change_id")) {
            bind(ps, h.kind(), payload, by, why, scope == null ? "" : scope.ltree(), subject, d.summary(), d.diffJson(), basis);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    /**
     * {@link #holds}, and for an agent, held by every person behind it too (its sponsor, or for an agent made before sponsors were
     * recorded, everyone who issued it a key): an agent proposes no more than the people answerable for it could. An agent with nobody
     * behind it, or with anyone behind it inactive, holds nothing.
     */
    static boolean holdsWithPeopleBehind(Connection c, String principal, String permission, String path) throws SQLException {
        if (!holds(c, principal, permission, path)) {
            return false;
        }
        String sponsor;
        try (PreparedStatement ps = c.prepareStatement("SELECT kind, sponsor FROM principals WHERE principal_id = ?")) {
            bind(ps, principal);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !"AGENT".equals(rs.getString(1))) {
                    return true;
                }
                sponsor = rs.getString(2);
            }
        }
        List<String> people = new ArrayList<>();
        if (sponsor != null) {
            people.add(sponsor);
        } else {
            try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT created_by FROM access_keys WHERE principal_id = ? AND created_by <> ?")) {
                bind(ps, principal, principal);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        people.add(rs.getString(1));
                    }
                }
            }
        }
        if (people.isEmpty()) {
            return false;
        }
        for (String person : people) {
            if (!holds(c, person, permission, path)) {             // holds() admits only an active principal
                return false;
            }
        }
        return true;
    }

    /** Whether an active principal holds the permission, through its roles or its groups' roles now, over the node at {@code path}. */
    private static boolean holds(Connection c, String principal, String permission, String path) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("WITH RECURSIVE ids(id, depth) AS (SELECT p.principal_id, 0 FROM principals p WHERE p.principal_id = ? "
                + "AND p.active UNION SELECT gm.group_id, ids.depth + 1 FROM group_members gm JOIN ids ON gm.member_id = ids.id WHERE gm.valid_from <= now() "
                + "AND (gm.valid_to IS NULL OR gm.valid_to > now()) AND gm.tx_to IS NULL AND ids.depth < " + PgAccessControl.MAX_GROUP_DEPTH + ") "
                + "SELECT 1 FROM role_assignments ra JOIN role_permissions rp ON rp.role_id = ra.role_id AND rp.permission = ? "
                + "WHERE ra.principal_id IN (SELECT id FROM ids) AND ra.scope_path @> ?::ltree AND ra.valid_from <= now() "
                + "AND (ra.valid_to IS NULL OR ra.valid_to > now()) AND ra.tx_to IS NULL LIMIT 1")) {
            bind(ps, principal, permission, path);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** The payload as PostgreSQL keeps it, so the handler reads at approval exactly the text it read at the proposal. */
    private static String canonical(Connection c, String json) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT ?::jsonb::text")) {
            bind(ps, json);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        } catch (SQLException e) {
            if ("22P02".equals(e.getSQLState())) {
                throw new IllegalArgumentException("the change's payload is not JSON");
            }
            throw e;
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------- reading

    /** The change if the viewer may see it (its proposer, or someone who could approve it); empty otherwise, as if it did not exist. */
    public Optional<Viewed> view(UUID id, String viewer) {
        expire();
        return tx(c -> {
            Viewer v = viewer(c, viewer);
            Row r = row(c, id, v, false);
            return r == null || !r.visible(v) ? Optional.empty() : Optional.of(r.viewed(v));
        });
    }

    /**
     * The changes the viewer may see, newest first: with {@code mine}, only those they proposed (in any state); {@code state} and
     * {@code kind} narrow further. At most {@value #LIST_LIMIT}.
     */
    public List<Viewed> list(String viewer, String state, String kind, boolean mine) {
        if (state != null && !STATES.contains(state)) {
            throw new Refusal(400, "state is one of " + String.join(", ", new java.util.TreeSet<>(STATES)));
        }
        expire();
        return tx(c -> {
            Viewer v = viewer(c, viewer);
            List<Row> rows = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(SELECT + "WHERE (?::text IS NULL OR ch.state = ?) AND (?::text IS NULL OR ch.kind = ?) "
                    + "AND (ch.proposed_by = ? OR (NOT ? AND EXISTS (SELECT 1 FROM unnest(?::text[], ?::text[]) AS v(permission, scope) "
                    + "WHERE v.permission = COALESCE(?::jsonb ->> ch.kind, 'change.approve') "
                    + "AND (NOT ? OR v.scope::ltree @> COALESCE(ch.scope_path, ''::ltree))))) "
                    + "ORDER BY ch.proposed_at DESC, ch.change_id LIMIT " + LIST_LIMIT)) {
                List<String> perms = new ArrayList<>(), scopes = new ArrayList<>();
                v.scopes.forEach((permission, held) -> held.forEach(scope -> {
                    perms.add(permission);
                    scopes.add(scope);
                }));
                bind(ps, v.id, v.id, state, state, kind, kind, v.id, mine, c.createArrayOf("text", perms.toArray()),
                        c.createArrayOf("text", scopes.toArray()), permissionsJson(v), strict);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(read(rs));
                    }
                }
            }
            List<Viewed> out = new ArrayList<>();
            for (Row r : rows) {
                finish(c, r, v);
                if (r.visible(v)) {
                    out.add(r.viewed(v));
                }
            }
            return out;
        });
    }

    // ---------------------------------------------------------------------------------------------------------------------- deciding

    /** Approves and applies the change in one transaction. {@code expectedKind}, if given, must match (the old per-kind URLs). */
    public Viewed approve(UUID id, String by, String note, String expectedKind) {
        String n = note == null || note.isBlank() ? null : note.strip();
        if (n != null && n.length() > MAX_TEXT) {
            throw new Refusal(400, "a note is at most " + MAX_TEXT + " characters");
        }
        expire();
        return act("change.approve", id.toString(), by, c -> {
            Viewer v = viewer(c, by);
            Row r = locked(c, id, v, expectedKind);
            waiting(r);
            ChangeHandler h = handlers.get(r.kind);
            if (h == null) {
                throw new Refusal(409, "this server cannot apply " + r.kind + " changes");
            }
            decider(r, v, "approve");
            String basis;
            try {
                basis = h.basis(c, r.payload);
            } catch (IllegalArgumentException e) {
                throw new Refusal(400, String.valueOf(e.getMessage()));
            } catch (IllegalStateException e) {
                throw new Refusal(409, String.valueOf(e.getMessage()));
            }
            if (r.basis != null && !r.basis.equals(basis)) {
                fail(c, r, by, "STALE: what this change alters moved since it was proposed");
                return new Refusal(409, "STALE: what this change alters moved since it was proposed; propose it again", true);
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT set_config('suci.change_id', ?, true), set_config('suci.change_proposer', ?, true)")) {
                bind(ps, id.toString(), r.proposer);
                ps.execute();
            }
            Savepoint before = c.setSavepoint();
            try {
                // decided before it is applied (S17): a row that names its change (records_change_check, barrier_grants_check) is written
                // while the change is already APPROVED by its second person; a failure rolls this back with the rest
                exec(c, "UPDATE admin_changes SET state = 'APPROVED', decided_by = ?, decided_at = now(), decision_note = ? WHERE change_id = ?", by, n, id);
                h.apply(c, r.payload, by);
            } catch (SQLException | RuntimeException e) {
                c.rollback(before);
                String why = failure(e);
                LOG.log(Level.WARNING, "change " + id + " (" + r.kind + ") failed to apply", e);
                fail(c, r, by, why);
                // a payload the handler cannot use is the request's fault (400); anything else is the state of things (409)
                return new Refusal(e instanceof IllegalArgumentException ? 400 : 409, "the change was approved but could not be applied: " + why, false);
            }
            exec(c, "UPDATE admin_changes SET state = 'APPLIED', applied_at = now() WHERE change_id = ?", id);
            audit(c, by, "change.approve", id.toString(), "ALLOWED", r.kind, n);
            return row(c, id, v, false).viewed(v);
        });
    }

    /** Rejects the change; the reason (at least {@value #MIN_REASON} characters) is kept as its decision note. */
    public Viewed reject(UUID id, String by, String reason, String expectedKind) {
        String why = reason == null ? "" : reason.strip();
        expire();
        return act("change.reject", id.toString(), by, c -> {
            Viewer v = viewer(c, by);
            Row r = locked(c, id, v, expectedKind);
            waiting(r);
            decider(r, v, "reject");
            if (why.length() < MIN_REASON || why.length() > MAX_TEXT) {
                throw new Refusal(400, "a reason of at least " + MIN_REASON + " characters is needed to reject a change");
            }
            exec(c, "UPDATE admin_changes SET state = 'REJECTED', decided_by = ?, decided_at = now(), decision_note = ? WHERE change_id = ?", by, why, id);
            audit(c, by, "change.reject", id.toString(), "ALLOWED", r.kind, why);
            return row(c, id, v, false).viewed(v);
        });
    }

    /** Its proposer takes the change back while it waits. Nobody decided it, so it records no decider. */
    public Viewed withdraw(UUID id, String by) {
        expire();
        return act("change.withdraw", id.toString(), by, c -> {
            Viewer v = viewer(c, by);
            Row r = locked(c, id, v, null);
            waiting(r);
            if (!r.proposer.equals(by)) {
                throw new Refusal(403, "only the person who proposed a change may withdraw it");
            }
            exec(c, "UPDATE admin_changes SET state = 'WITHDRAWN', decided_at = now(), decision_note = 'withdrawn by the proposer' WHERE change_id = ?", id);
            audit(c, by, "change.withdraw", id.toString(), "ALLOWED", r.kind, null);
            return row(c, id, v, false).viewed(v);
        });
    }

    /** Expires every change that waited past its expiry; each is audited. Returns how many. */
    public int expire() {
        return tx(c -> {
            int n = 0;
            try (PreparedStatement ps = c.prepareStatement("UPDATE admin_changes SET state = 'EXPIRED', decided_at = now(), "
                    + "decision_note = 'nobody decided it in time' WHERE state = 'PROPOSED' AND expires_at <= now() RETURNING change_id, kind")) {
                try (ResultSet rs = ps.executeQuery()) {
                    List<String[]> done = new ArrayList<>();
                    while (rs.next()) {
                        done.add(new String[] {rs.getString(1), rs.getString(2)});
                    }
                    for (String[] d : done) {
                        audit(c, "system", "change.expire", d[0], "ALLOWED", d[1], null);
                        n++;
                    }
                }
            }
            return n;
        });
    }

    // -------------------------------------------------------------------------------------------------------------------------- rules

    private static void waiting(Row r) {
        if (!"PROPOSED".equals(r.state)) {
            throw new Refusal(409, "this change is " + r.state.toLowerCase() + ", no longer waiting");
        }
        if (!r.expiresAt.isAfter(Instant.now())) {
            throw new Refusal(409, "this change expired unapproved");
        }
    }

    /** Four eyes, then the approver's right over the scope, both read in the deciding transaction. */
    private void decider(Row r, Viewer v, String verb) {
        if (r.sameAsProposer) {
            throw new Refusal(403, "four eyes: whoever proposed a change, or an agent or sponsor of theirs, may not " + verb + " it");
        }
        if (r.sameAsSubject) {
            throw new Refusal(403, "four eyes: the person this change is about, or an agent, sponsor or member of theirs, may not " + verb + " it");
        }
        if (!v.covers(r.kind, r.scopePath, strict)) {
            throw new Refusal(403, "deciding this change needs " + permission(r.kind) + " over " + (r.scope == null ? "the whole installation" : r.scope));
        }
    }

    private void fail(Connection c, Row r, String by, String why) throws SQLException {
        exec(c, "UPDATE admin_changes SET state = 'FAILED', decided_by = ?, decided_at = now(), failure = ? WHERE change_id = ?", by, why, r.id);
        audit(c, by, "change.approve", r.id.toString(), "FAILED", r.kind, why);
    }

    /** One sentence for the change's record: the handler's own refusal, or the database's message for a rule it enforces; never SQL. */
    private static String failure(Exception e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        if (e instanceof SQLException) {
            int at = m.indexOf("suci: ");
            if (at < 0) {
                return "storing it failed";
            }
            m = m.substring(at + "suci: ".length());
        }
        m = m.lines().findFirst().orElse("").strip();
        if (m.isEmpty()) {
            return "applying it failed";
        }
        return m.length() > 300 ? m.substring(0, 300) : m;
    }

    // -------------------------------------------------------------------------------------------------------------------------- rows

    private static final String SELECT = "SELECT ch.change_id, ch.kind, ch.state, ch.summary, ch.proposed_by, ch.subject_principal, "
            + "COALESCE(ch.scope_path, ''::ltree)::text, n.call_number, ch.proposed_at, ch.expires_at, ch.decided_by, ch.decided_at, ch.decision_note, "
            + "ch.reason, ch.failure, ch.diff::text, ch.payload::text, ch.basis_sha256, same_person(?, ch.proposed_by), "
            + "COALESCE(same_person(?, ch.subject_principal), FALSE) FROM admin_changes ch LEFT JOIN library_nodes n ON n.ltree_path = ch.scope_path ";

    private static final String APPROVE = "change.approve";

    private String permission(String kind) {
        ChangeHandler h = handlers.get(kind);
        return h == null ? APPROVE : h.approvePermission();
    }

    /** Who is looking: their identities (themselves and the groups they are in now) and where they hold each approving permission. */
    private record Viewer(String id, Set<String> ids, Map<String, List<String>> scopes, Map<String, String> permissions) {
        boolean covers(String kind, String path, boolean strict) {
            return scopes.getOrDefault(permissions.getOrDefault(kind, APPROVE), List.of()).stream()
                    .anyMatch(s -> !strict || s.isEmpty() || path.equals(s) || path.startsWith(s + "."));
        }
    }

    private final class Row {
        UUID id;
        String kind, state, summary, proposer, subject, scopePath, scope, decidedBy, decisionNote, reason, failure, diff, payload, basis;
        Instant proposedAt, expiresAt, decidedAt;
        boolean sameAsProposer, sameAsSubject;

        boolean visible(Viewer v) {
            return proposer.equals(v.id) || v.covers(kind, scopePath, strict);
        }

        Viewed viewed(Viewer v) {
            boolean open = "PROPOSED".equals(state) && expiresAt.isAfter(Instant.now());
            boolean decide = open && !sameAsProposer && !sameAsSubject && v.covers(kind, scopePath, strict);
            return new Viewed(new Change(id, kind, state, summary, proposer, subject, scope, proposedAt, expiresAt, decidedBy, decidedAt, decisionNote,
                    reason, failure, diff), open || decide ? new You(decide, decide, open && proposer.equals(v.id)) : You.NOTHING);
        }
    }

    /** Kinds and permissions are fixed identifiers of this server, so they need no escaping. */
    private static String permissionsJson(Viewer v) {
        return v.permissions.entrySet().stream().map(e -> "\"" + e.getKey() + "\":\"" + e.getValue() + "\"")
                .collect(java.util.stream.Collectors.joining(",", "{", "}"));
    }

    private Row read(ResultSet rs) throws SQLException {
        Row r = new Row();
        r.id = rs.getObject(1, UUID.class);
        r.kind = rs.getString(2);
        r.state = rs.getString(3);
        r.summary = rs.getString(4);
        r.proposer = rs.getString(5);
        r.subject = rs.getString(6);
        r.scopePath = rs.getString(7);
        r.scope = rs.getString(8);
        r.proposedAt = instant(rs, 9);
        r.expiresAt = instant(rs, 10);
        r.decidedBy = rs.getString(11);
        r.decidedAt = instant(rs, 12);
        r.decisionNote = rs.getString(13);
        r.reason = rs.getString(14);
        r.failure = rs.getString(15);
        r.diff = rs.getString(16);
        r.payload = rs.getString(17);
        r.basis = rs.getString(18);
        r.sameAsProposer = rs.getBoolean(19);
        r.sameAsSubject = rs.getBoolean(20);
        return r;
    }

    private Row row(Connection c, UUID id, Viewer v, boolean lock) throws SQLException {
        Row r;
        try (PreparedStatement ps = c.prepareStatement(SELECT + "WHERE ch.change_id = ?" + (lock ? " FOR UPDATE OF ch" : ""))) {
            bind(ps, v.id, v.id, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                r = read(rs);
            }
        }
        finish(c, r, v);
        return r;
    }

    private void finish(Connection c, Row r, Viewer v) throws SQLException {
        if (r.basis == null) {
            legacy(c, r, v);
        }
        if (r.subject != null && v.ids.contains(r.subject)) {
            r.sameAsSubject = true;                         // a member of the group the change is about
        }
    }

    /**
     * A change proposed before Sprint 9 was stored without its scope or subject: its handler reads them from the payload. Without a
     * handler (or a payload it cannot read) it stays at the whole installation, the strictest scope.
     */
    private void legacy(Connection c, Row r, Viewer v) throws SQLException {
        ChangeHandler h = handlers.get(r.kind);
        if (h == null) {
            return;
        }
        try {
            CallNumber scope = h.scope(r.payload);
            r.scopePath = scope == null ? "" : scope.ltree();
            r.scope = scope == null ? null : scope.toString();
            r.subject = h.subject(r.payload).orElse(null);
            r.sameAsSubject = PgPeople.samePerson(c, v.id, r.subject);
        } catch (IllegalArgumentException e) {
            r.scopePath = "";
            r.scope = null;
        }
    }

    /** The change locked for a decision; 404 when it does not exist, the viewer may not see it, or it is of another kind than the URL's. */
    private Row locked(Connection c, UUID id, Viewer v, String expectedKind) throws SQLException {
        Row r = row(c, id, v, true);
        if (r == null || !r.visible(v) || (expectedKind != null && !expectedKind.equals(r.kind))) {
            throw new Refusal(404, "there is no change " + id);
        }
        return r;
    }

    private Viewer viewer(Connection c, String principal) throws SQLException {
        Set<String> ids = new LinkedHashSet<>();
        try (PreparedStatement ps = c.prepareStatement("WITH RECURSIVE ids(id, depth) AS (SELECT ?::text, 0 UNION SELECT gm.group_id, ids.depth + 1 "
                + "FROM group_members gm JOIN ids ON gm.member_id = ids.id WHERE gm.valid_from <= now() AND (gm.valid_to IS NULL OR gm.valid_to > now()) "
                + "AND gm.tx_to IS NULL AND ids.depth < " + PgAccessControl.MAX_GROUP_DEPTH + ") SELECT DISTINCT id FROM ids")) {
            bind(ps, principal);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getString(1));
                }
            }
        }
        Map<String, String> permissions = new TreeMap<>();
        handlers.values().forEach(h -> permissions.put(h.kind(), h.approvePermission()));
        Set<String> wanted = new LinkedHashSet<>(permissions.values());
        wanted.add(APPROVE);
        Map<String, List<String>> scopes = new TreeMap<>();
        // only an active person decides: never an agent, a service or a group
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT rp.permission, ra.scope_path::text FROM role_assignments ra JOIN role_permissions rp "
                + "ON rp.role_id = ra.role_id AND rp.permission = ANY(?) WHERE ra.principal_id = ANY(?) AND ra.valid_from <= now() "
                + "AND (ra.valid_to IS NULL OR ra.valid_to > now()) AND ra.tx_to IS NULL "
                + "AND EXISTS (SELECT 1 FROM principals p WHERE p.principal_id = ? AND p.active AND p.kind = 'USER')")) {
            bind(ps, c.createArrayOf("text", wanted.toArray()), c.createArrayOf("text", ids.toArray()), principal);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    scopes.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
                }
            }
        }
        ids.remove(principal);
        return new Viewer(principal, ids, scopes, permissions);
    }

    // ----------------------------------------------------------------------------------------------------------------------- plumbing

    private void audit(Connection c, String by, String action, String target, String outcome, String kind, String note) throws SQLException {
        exec(c, "INSERT INTO audit_log (principal_id, action, target, outcome, detail, node_id) VALUES (?, ?, ?, ?, "
                + "jsonb_strip_nulls(jsonb_build_object('kind', ?::text, 'note', ?::text)), ?)", by, action, target, outcome, kind, note, nodeId);
    }

    private void auditAlone(String by, String action, String target, String outcome, String note) {
        try (Connection c = ds.getConnection()) {
            audit(c, by, action, target, outcome, null, note);
        } catch (SQLException e) {
            LOG.log(Level.SEVERE, "the audit log refused a line for " + action + " " + target, e);
        }
    }

    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    /**
     * One audited transition. The work returns its result, or a {@link Refusal} to be thrown after what it recorded (a FAILED or STALE
     * change) is committed. A refusal thrown instead rolls everything back and is audited DENIED; any other failure is audited FAILED.
     */
    @SuppressWarnings("unchecked")
    private <T> T act(String action, String target, String by, Work<Object> work) {
        Object out;
        try {
            out = tx(work);
        } catch (Refusal e) {
            auditAlone(by, action, target, "DENIED", e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            auditAlone(by, action, target, "FAILED", "the change store failed");
            throw e;
        }
        if (out instanceof Refusal r) {
            throw r;
        }
        return (T) out;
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
            throw new IllegalStateException("the change store failed: " + e.getMessage(), e);
        }
    }

    private static int exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        }
    }
}
