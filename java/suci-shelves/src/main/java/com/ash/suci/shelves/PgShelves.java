// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.ReaderSql;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Shelves in PostgreSQL (S13 §1 and the §3 rules that touch it). A Shelf is a selector, never a grant: every member answer is the reader's own
 * scope intersected with the Shelf's membership ({@link MembershipSql}), and nothing here stores or serves a count, a match total or a backfill
 * percentage. A Shelf the caller may not see, one that does not exist, an expired Study Table and a retired Shelf all answer the same 404
 * ("There is no shelf X."), and so does a node the caller cannot read and a missing one.
 *
 * <p>Every call writes one audit line ({@code shelf.*}): ALLOWED in the change's own transaction, DENIED for a 404 or 403, FAILED otherwise.
 *
 * <p>Stateless apart from the pool: no field changes after construction, so one instance serves every thread.
 */
public final class PgShelves {

    /** Members per page, at most. */
    public static final int MAX_PAGE = 200;

    /** Dynamic rules per installation, at most (S13 §2). */
    public static final int MAX_RULES = 2_000;

    private static final Set<String> MODES = Set.of("STATIC", "DYNAMIC", "HYBRID");

    private final DataSource ds;
    private final String nodeId;
    private final TypeExpander types;

    public PgShelves(DataSource ds, String nodeId, TypeExpander types) {
        this.ds = ds;
        this.nodeId = nodeId;
        this.types = types;
    }

    // ---- what callers send and get ------------------------------------------------------------------------------------------------

    /** A new Shelf. {@code days}: a Study Table's lifetime (default 30, at most 90); ignored otherwise. */
    public record Draft(String kind, CallNumber home, String name, String description, String mode, String rule, Integer days) {
    }

    /** One member to add: a Volume, or a Stack or Wing standing for its subtree; a pin names an Edition of a Volume. */
    public record MemberSpec(CallNumber node, String effect, Integer pinnedEditionNo) {
    }

    /** A Shelf as its viewer may see it. {@code rule} and {@code nodes} are for editors only (null for viewers). */
    public record ShelfView(UUID id, String kind, String home, String owner, String name, String description, String mode, String state, int version,
            Instant expiresAt, boolean editable, String rule, List<StaticNode> nodes, String etag) {
    }

    /** A hand-picked node, for editors. */
    public record StaticNode(String callNumber, String effect, Integer pinnedEditionNo) {
    }

    /** A member the reader sees: {@code via} STATIC, RULE or PIN. */
    public record Member(String callNumber, String title, int editionNo, UUID cardId, String via) {
    }

    /** A page of members: no total, ever. {@code cursor} null on the last page. */
    public record MemberPage(List<Member> members, String cursor) {
    }

    /** A page of Shelves. */
    public record ShelfPage(List<ShelfView> shelves, String cursor) {
    }

    /** Whom a share is for: their kind (USER, GROUP, AGENT) and their {@code content.read}, met for an agent. */
    public record Grantee(String principalId, String kind, NodeScope read) {
    }

    /** A share either applied at once ({@code direct}) or, with the sentence saying why, left for maker-checker ({@code shelf.share}). */
    public record ShareOutcome(boolean direct, String reason) {
    }

    /** A Shelf's identity row, with its owner's sponsor when the owner is an agent. */
    record Shelf(UUID id, String kind, UUID homeId, CallNumber home, String owner, String ownerSponsor, Instant createdAt) {
    }

    /** A version row. */
    record Version(int version, String name, String description, String mode, String rule, String compiledFor, Instant expiresAt, String state,
            Instant txFrom) {
    }

    // ---- reads -----------------------------------------------------------------------------------------------------------------------

    /** The Shelf as the viewer may see it now. */
    public ShelfView get(Viewer v, UUID id) {
        return read(v, "shelf.read", id, c -> view(c, v, visibleNow(c, v, id)));
    }

    /**
     * The members the viewer sees at (validAt, knownAt), in path order, at most {@code limit} (1 to 200), after {@code cursor} (from the
     * previous page; null from the start).
     */
    public MemberPage members(Viewer v, UUID id, Instant validAt, Instant knownAt, String cursor, int limit) {
        return members(v, v.read(), id, validAt, knownAt, cursor, limit);
    }

    /**
     * {@link #members(Viewer, UUID, Instant, Instant, String, int)} with the members cut to {@code memberRead} (S14 §5: as of a time, the
     * reader's scope then met with their scope now, which the caller passes; never wider than {@code v.read()}). Whether the Shelf is there
     * for the viewer is still decided by their scope now.
     */
    public MemberPage members(Viewer v, NodeScope memberRead, UUID id, Instant validAt, Instant knownAt, String cursor, int limit) {
        int n = Math.clamp(limit, 1, MAX_PAGE);
        String after = cursor == null ? null : decodeCursor(cursor);
        Instant va = validAt == null ? Instant.now() : validAt, ka = knownAt == null ? Instant.now() : knownAt;
        return read(v, "shelf.members.read", id, c -> {
            Shelf s = visibleAt(c, v, id, ka);
            MembershipSql.Target t = target(c, s, va, ka);
            String sql = MembershipSql.members(t, memberRead, v.curate(), va, ka, after, n + 1);
            List<Member> out = new ArrayList<>();
            String last = null;
            boolean more = false;
            if (sql != null) {
                try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (out.size() == n) {
                            more = true;
                            break;
                        }
                        last = rs.getString(2);
                        out.add(new Member(rs.getString(3), rs.getString(4), rs.getInt(6), rs.getObject(5, UUID.class), rs.getString(7)));
                    }
                }
            }
            return new MemberPage(out, more ? encodeCursor(last) : null);
        });
    }

    /**
     * The Shelf as it stands at (validAt, knownAt), for Tier C and {@code shelf=} on search: resolve here, then embed
     * {@link MembershipSql#cards}. Answers the same 404 as every other read.
     */
    public MembershipSql.Target resolve(Viewer v, UUID id, Instant validAt, Instant knownAt) {
        return read(v, "shelf.resolve", id, c -> target(c, visibleAt(c, v, id, knownAt), validAt, knownAt));
    }

    /** The Shelves the viewer sees now, by id, optionally of one kind and homed under one node. */
    public ShelfPage list(Viewer v, String kind, CallNumber under, String cursor, int limit) {
        int n = Math.clamp(limit, 1, MAX_PAGE);
        if (kind != null && !kind.equals("SHELF") && !kind.equals("STUDY_TABLE")) {
            throw ShelfException.invalid("A kind is SHELF or STUDY_TABLE.");
        }
        UUID after = cursor == null ? null : uuidCursor(cursor);
        return read(v, "shelf.list", under == null ? null : under.toString(), c -> {
            String underPath = null;
            if (under != null) {
                underPath = node(c, v, under).path();
            }
            List<ShelfView> out = new ArrayList<>();
            if (v.holdsNothing()) {
                return new ShelfPage(out, null);
            }
            UUID from = after;
            boolean more = false;
            while (out.size() <= n) {
                List<UUID> batch = candidates(c, v, kind, underPath, from, n * 2);
                for (UUID id : batch) {
                    from = id;
                    Shelf s = shelf(c, id);
                    if (s != null && visibleNow(c, v, s)) {
                        if (out.size() == n) {
                            more = true;
                            break;
                        }
                        out.add(view(c, v, s));
                    }
                }
                if (more || batch.size() < n * 2) {
                    break;
                }
            }
            return new ShelfPage(out, more ? encodeCursor(out.getLast().id().toString()) : null);
        });
    }

    /** A rule checked and compiled under the author's own scope, in the form an editor reads; nothing is written. */
    public String validateRule(Viewer v, String ruleJson) {
        return read(v, "shelf.rule.validate", null, c -> {
            noAgentRules(v);
            ShelfRule r = resolveRule(c, v, ShelfRule.parse(ruleJson));
            RuleSql.compile(r, types, List.of());
            return ShelfRule.display(r, id -> callNumberOf(c, id));
        });
    }

    /**
     * The first page of what a rule would select, under the author's own scope only: the author's visible Volumes under the rule's top-level
     * roots, the Edition the author sees of each, kept when the rule matches it. No cursor and no total.
     */
    public List<Member> preview(Viewer v, String ruleJson, int limit) {
        int n = Math.clamp(limit, 1, MAX_PAGE);
        return read(v, "shelf.rule.preview", null, c -> {
            noAgentRules(v);
            ShelfRule r = resolveRule(c, v, ShelfRule.parse(ruleJson));
            RuleSql.Compiled k = RuleSql.compile(r, types, List.of());
            List<Member> out = new ArrayList<>();
            if (v.read().empty()) {
                return out;
            }
            String sql = "SELECT vol.call_number, vol.display_name, cc.version_num, cc.card_id FROM library_nodes vol "
                    + "CROSS JOIN LATERAL (SELECT " + ReaderSql.editionNow("vol.node_id") + " AS e) x JOIN catalog_cards cc ON cc.card_id = x.e "
                    + "WHERE vol.node_type = 'VOLUME' AND " + v.read().sql("vol.ltree_path")
                    + " AND EXISTS (SELECT 1 FROM library_nodes rt WHERE rt.node_id = ANY (?::uuid[]) AND vol.ltree_path <@ rt.ltree_path) AND "
                    + k.sql("cc") + " ORDER BY vol.ltree_path LIMIT ?";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setArray(1, c.createArrayOf("uuid", k.roots().toArray()));
                int i = k.bind(ps, 2);
                ps.setInt(i, n);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Member(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getObject(4, UUID.class), "RULE"));
                    }
                }
            }
            return out;
        });
    }

    // ---- writes ----------------------------------------------------------------------------------------------------------------------

    /** Makes a Shelf or a Study Table, owned by the caller. A rule writes a PENDING version and its backfill in the same transaction. */
    public ShelfView create(Viewer v, Draft d) {
        return write(v, "shelf.create", null, c -> {
            if (d.rule() != null) {
                // first, before the shelves row's key-share lock on its home: a node move holds the roots' lock exclusive and then waits
                // for that row, so taking the lock after the insert would deadlock against a moving Wing
                rootsShared(c);
            }
            if (v.holdsNothing()) {
                throw ShelfException.forbidden("This agent has nobody answerable for it, so it may make nothing.");
            }
            String kind = d.kind() == null ? "SHELF" : d.kind();
            if (!kind.equals("SHELF") && !kind.equals("STUDY_TABLE")) {
                throw ShelfException.invalid("Only Shelves and Study Tables can be made.");
            }
            String mode = d.mode() == null ? "STATIC" : d.mode();
            if (!MODES.contains(mode)) {
                throw ShelfException.invalid("A mode is STATIC, DYNAMIC or HYBRID.");
            }
            String name = name(d.name());
            String description = description(d.description());
            Node home = d.home() == null ? null : node(c, v, d.home());
            if (home != null && !home.type().equals("LIBRARY") && !home.type().equals("WING")) {
                throw ShelfException.invalid("A Shelf's home is a Library or a Wing.");
            }
            Integer days = null;
            if (kind.equals("SHELF")) {
                if (v.agent()) {
                    throw ShelfException.forbidden("An agent may only make its own Study Tables.");
                }
                if (home == null) {
                    throw ShelfException.invalid("A Shelf needs a home, a Library or a Wing.");
                }
                if (!v.permits().holds(ShelfVocabulary.CREATE, home.callNumber()) || !v.curate().covers(home.callNumber())) {
                    throw ShelfException.forbidden("Making a Shelf at " + home.callNumber() + " needs shelf.create and content.curate there.");
                }
            } else {
                if (!mode.equals("STATIC") || d.rule() != null) {
                    throw ShelfException.invalid("A Study Table is static and takes no rule.");
                }
                days = d.days() == null ? ShelfVocabulary.STUDY_TABLE_DAYS : d.days();
                if (days < 1 || days > ShelfVocabulary.STUDY_TABLE_MAX_DAYS) {
                    throw ShelfException.invalid("A Study Table lasts from 1 to " + ShelfVocabulary.STUDY_TABLE_MAX_DAYS + " days.");
                }
                if (!v.permits().holds(ShelfVocabulary.CREATE, home == null ? null : home.callNumber())) {
                    throw ShelfException.forbidden("Making a Study Table needs shelf.create.");
                }
            }
            ShelfRule rule = null;
            RuleSql.Compiled compiled = null;
            if (!mode.equals("STATIC")) {
                noAgentRules(v);
                if (d.rule() == null) {
                    throw ShelfException.invalid("A " + mode.toLowerCase() + " Shelf needs a rule.");
                }
                rule = resolveRule(c, v, ShelfRule.parse(d.rule()));
                compiled = RuleSql.compile(rule, types, List.of());
                ruleCap(c);
            } else if (d.rule() != null) {
                throw ShelfException.invalid("A static Shelf takes no rule.");
            }
            UUID id;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelves (kind, home_node_id, owner, created_by) VALUES (?, ?, ?, ?) RETURNING shelf_id")) {
                ps.setString(1, kind);
                ps.setObject(2, home == null ? null : home.id());
                ps.setString(3, v.principal());
                ps.setString(4, v.principal());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    id = rs.getObject(1, UUID.class);
                }
            }
            if (compiled == null) {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_versions (shelf_id, version, name, description, mode, expires_at, state, "
                        + "active_from, created_by) VALUES (?, 1, ?, ?, 'STATIC', now() + make_interval(days => ?), 'ACTIVE', now(), ?)")) {
                    ps.setObject(1, id);
                    ps.setString(2, name);
                    ps.setString(3, description);
                    if (days == null) {
                        ps.setNull(4, java.sql.Types.INTEGER);
                    } else {
                        ps.setInt(4, days);
                    }
                    ps.setString(5, v.principal());
                    ps.executeUpdate();
                }
                if (days != null) {
                    // the expiry runs on the background workers when it falls due
                    try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload, available_at) "
                            + "SELECT ?, ?, jsonb_build_object('shelfId', ?::text), expires_at FROM shelf_versions WHERE shelf_id = ? AND tx_to IS NULL")) {
                        ps.setString(1, ShelfVocabulary.EXPIRE_WORK);
                        ps.setString(2, id.toString());
                        ps.setString(3, id.toString());
                        ps.setObject(4, id);
                        ps.executeUpdate();
                    }
                }
            } else {
                pending(c, id, 1, name, description, mode, rule, compiled, v.principal());
            }
            return id;
        }, (c, id) -> view(c, v, shelf(c, id)));
    }

    /**
     * Changes the rule (DYNAMIC or HYBRID: a new PENDING version and its backfill; readers keep the old rule until the backfill switches) or
     * drops it (STATIC: a new ACTIVE version at once). A PENDING version still being built is abandoned.
     */
    public ShelfView changeRule(Viewer v, UUID id, String mode, String ruleJson, String ifMatch) {
        return write(v, "shelf.rule.change", id.toString(), c -> {
            Shelf s = editable(c, v, id);
            noAgentRules(v);
            if (s.kind().equals("STUDY_TABLE")) {
                throw ShelfException.invalid("A Study Table is static and takes no rule.");
            }
            if (!MODES.contains(String.valueOf(mode))) {
                throw ShelfException.invalid("A mode is STATIC, DYNAMIC or HYBRID.");
            }
            etag(c, id, ifMatch);
            Version cur = current(c, id);
            int next = nextVersion(c, id);
            ShelfVersions.abandon(c, id);
            if (mode.equals("STATIC")) {
                if (ruleJson != null) {
                    throw ShelfException.invalid("A static Shelf takes no rule.");
                }
                ShelfVersions.replace(c, id, "state = 'ACTIVE'", "SUPERSEDED", "NULL");
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_versions (shelf_id, version, name, description, mode, state, active_from, "
                        + "created_by) VALUES (?, ?, ?, ?, 'STATIC', 'ACTIVE', now(), ?)")) {
                    ps.setObject(1, id);
                    ps.setInt(2, next);
                    ps.setString(3, cur.name());
                    ps.setString(4, cur.description());
                    ps.setString(5, v.principal());
                    ps.executeUpdate();
                }
                return id;
            }
            if (ruleJson == null) {
                throw ShelfException.invalid("A " + mode.toLowerCase() + " Shelf needs a rule.");
            }
            ShelfRule rule = resolveRule(c, v, ShelfRule.parse(ruleJson));
            RuleSql.Compiled compiled = RuleSql.compile(rule, types, List.of());
            if (cur.rule() == null) {
                ruleCap(c);
            }
            pending(c, id, next, cur.name(), cur.description(), mode, rule, compiled, v.principal());
            return id;
        }, (c, x) -> view(c, v, shelf(c, x)));
    }

    /** Renames or redescribes a Shelf, or moves a Study Table's expiry (at most 90 days after it was made). Null leaves a field as it is. */
    public ShelfView update(Viewer v, UUID id, String name, String description, Instant expiresAt, String ifMatch) {
        return write(v, "shelf.update", id.toString(), c -> {
            Shelf s = editable(c, v, id);
            etag(c, id, ifMatch);
            Version cur = current(c, id);
            String n = name == null ? cur.name() : name(name);
            String d = description == null ? cur.description() : description(description);
            Instant exp = cur.expiresAt();
            if (expiresAt != null) {
                if (!s.kind().equals("STUDY_TABLE")) {
                    throw ShelfException.invalid("Only a Study Table expires.");
                }
                Instant max = s.createdAt().plus(java.time.Duration.ofDays(ShelfVocabulary.STUDY_TABLE_MAX_DAYS));
                if (!expiresAt.isAfter(Instant.now()) || expiresAt.isAfter(max)) {
                    throw ShelfException.invalid("A Study Table expires in the future and within " + ShelfVocabulary.STUDY_TABLE_MAX_DAYS + " days of being made.");
                }
                exp = expiresAt;
            }
            try (PreparedStatement ps = c.prepareStatement("WITH old AS (UPDATE shelf_versions SET tx_to = now() WHERE shelf_id = ? AND tx_to IS NULL "
                    + "AND state IN ('ACTIVE', 'PENDING') RETURNING *) INSERT INTO shelf_versions (shelf_id, version, name, description, mode, rule, rule_sha256, "
                    + "compiled_for, expires_at, state, active_from, created_by, valid_from) SELECT shelf_id, version, ?, ?, mode, rule, rule_sha256, compiled_for, "
                    + "?, state, active_from, created_by, valid_from FROM old")) {
                ps.setObject(1, id);
                ps.setString(2, n);
                ps.setString(3, d);
                ps.setTimestamp(4, exp == null ? null : Timestamp.from(exp));
                ps.executeUpdate();
            }
            if (expiresAt != null) {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload, available_at) VALUES (?, ?, "
                        + "jsonb_build_object('shelfId', ?::text), ?)")) {
                    ps.setString(1, ShelfVocabulary.EXPIRE_WORK);
                    ps.setString(2, id.toString());
                    ps.setString(3, id.toString());
                    ps.setTimestamp(4, Timestamp.from(exp));
                    ps.executeUpdate();
                }
            }
            return id;
        }, (c, x) -> view(c, v, shelf(c, x)));
    }

    /** Retires a Shelf: its versions close and its shares end. Nothing is deleted; as-of reads stay with the owner and auditors. */
    public void retire(Viewer v, UUID id) {
        write(v, "shelf.retire", id.toString(), c -> {
            Shelf s = visibleNow(c, v, id);
            boolean may = s.kind().equals("SHELF") ? !v.agent() && v.curate().covers(s.home()) : s.owner().equals(v.principal());
            if (!may) {
                throw ShelfException.forbidden(s.kind().equals("SHELF") ? "Retiring a Shelf needs content.curate at its home." : "Only its owner may retire a Study Table.");
            }
            close(c, id);
            return id;
        }, (c, x) -> null);
    }

    /** Adds members. A node the caller cannot read answers the same 404 as a missing one. Adding what is already there changes nothing. */
    public void addMembers(Viewer v, UUID id, List<MemberSpec> specs) {
        write(v, "shelf.members.add", id.toString(), c -> {
            Shelf s = editable(c, v, id);
            Version cur = current(c, id);
            if (specs == null || specs.isEmpty() || specs.size() > MAX_PAGE) {
                throw ShelfException.invalid("Add from 1 to " + MAX_PAGE + " members at a time.");
            }
            for (MemberSpec m : specs) {
                String effect = m.effect() == null ? "INCLUDE" : m.effect();
                if (!effect.equals("INCLUDE") && !effect.equals("EXCLUDE")) {
                    throw ShelfException.invalid("A member is INCLUDE or EXCLUDE.");
                }
                if (effect.equals("INCLUDE") && cur.mode().equals("DYNAMIC")) {
                    throw ShelfException.invalid("A dynamic Shelf takes no hand-picked members; make it hybrid.");
                }
                if (effect.equals("EXCLUDE") && s.kind().equals("STUDY_TABLE")) {
                    throw ShelfException.invalid("A Study Table only includes.");
                }
                Node n = node(c, v, m.node());
                if (n.type().equals("LIBRARY")) {
                    throw ShelfException.invalid("A member is a Volume, a Stack or a Wing.");
                }
                UUID pin = null;
                if (m.pinnedEditionNo() != null) {
                    if (!effect.equals("INCLUDE") || !n.type().equals("VOLUME")) {
                        throw ShelfException.invalid("Only an included Volume is pinned.");
                    }
                    pin = pinnable(c, v, n, m.pinnedEditionNo());
                }
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_members (shelf_id, node_id, effect, pinned_card, added_by) SELECT ?, ?, ?, ?, ? "
                        + "WHERE NOT EXISTS (SELECT 1 FROM shelf_members WHERE shelf_id = ? AND node_id = ? AND effect = ? AND pinned_card IS NOT DISTINCT FROM ? "
                        + "AND tx_to IS NULL AND valid_to IS NULL)")) {
                    ps.setObject(1, id);
                    ps.setObject(2, n.id());
                    ps.setString(3, effect);
                    ps.setObject(4, pin);
                    ps.setString(5, v.principal());
                    ps.setObject(6, id);
                    ps.setObject(7, n.id());
                    ps.setString(8, effect);
                    ps.setObject(9, pin);
                    ps.executeUpdate();
                }
            }
            return id;
        }, (c, x) -> null);
    }

    /** Removes a node's member rows (of one effect, or both when null). */
    public void removeMember(Viewer v, UUID id, CallNumber node, String effect) {
        write(v, "shelf.members.remove", id.toString(), c -> {
            editable(c, v, id);
            Node n = node(c, v, node);
            try (PreparedStatement ps = c.prepareStatement("UPDATE shelf_members SET tx_to = now() WHERE shelf_id = ? AND node_id = ? AND tx_to IS NULL "
                    + "AND (?::text IS NULL OR effect = ?)")) {
                ps.setObject(1, id);
                ps.setObject(2, n.id());
                ps.setString(3, effect);
                ps.setString(4, effect);
                if (ps.executeUpdate() == 0) {
                    throw new ShelfException(ShelfException.Kind.NOT_FOUND, node + " is not on this shelf.");
                }
            }
            return id;
        }, (c, x) -> null);
    }

    /**
     * Shares a Shelf. Applied at once only for its owner's VIEW share of a Study Table, to a person who reads its home Wing; otherwise nothing is
     * written and the reason is returned, for the caller to file as the maker-checker kind {@code shelf.share} and apply with
     * {@link #applyShare} when it is approved; that call is audited {@code shelf.share.propose}. Agents never share.
     */
    public ShareOutcome share(Viewer v, UUID id, Grantee grantee, String role) {
        // a share left for maker-checker writes nothing: its line is the proposal's own action, never a share ALLOWED
        return write(v, "shelf.share", (ShareOutcome out) -> out.direct() ? "shelf.share" : "shelf.share.propose", id.toString(), c -> {
            if (v.agent()) {
                throw ShelfException.forbidden("An agent may not share a Shelf.");
            }
            Shelf s = editable(c, v, id);
            if (!"VIEW".equals(role) && !"EDIT".equals(role)) {
                throw ShelfException.invalid("A share is VIEW or EDIT.");
            }
            principal(c, grantee.principalId());
            String reason = null;
            if (!s.kind().equals("STUDY_TABLE") || !s.owner().equals(v.principal())) {
                reason = "A share of a Shelf needs approval.";
            } else if (role.equals("EDIT")) {
                reason = "An EDIT share needs approval.";
            } else if (!"USER".equals(grantee.kind())) {
                reason = "A share to a group or an agent needs approval.";
            } else if (s.home() == null || !grantee.read().covers(s.home())) {
                reason = "A share to someone who cannot read the Study Table's home needs approval.";
            }
            if (reason != null) {
                return new ShareOutcome(false, reason);
            }
            writeShare(c, id, grantee.principalId(), role, v.principal(), null);
            return new ShareOutcome(true, null);
        }, (c, out) -> out);
    }

    /**
     * Applies an approved share in the approval's own transaction ({@code shelf.share} handler). An EDIT grant needs the grantee to see every
     * node the Shelf names, checked now. Refuses with IllegalStateException (one sentence) when the Shelf is gone or the grantee falls short.
     */
    public void applyShare(Connection c, UUID id, Grantee grantee, String role, String sharedBy, UUID changeId) throws SQLException {
        Shelf s = shelf(c, id);
        if (s == null || !live(c, id)) {
            throw new IllegalStateException("There is no shelf " + id + ".");
        }
        if (role.equals("EDIT")) {
            for (CallNumber n : referenced(c, id)) {
                if (!grantee.read().covers(n)) {
                    throw new IllegalStateException("The grantee cannot see every node this shelf names.");
                }
            }
        }
        writeShare(c, id, grantee.principalId(), role, sharedBy, changeId);
        audit(c, sharedBy, null, "shelf.share", id.toString(), "ALLOWED", "{\"changeId\": \"" + changeId + "\"}");
    }

    /** Ends a share at once (revoking never waits for approval). */
    public void revoke(Viewer v, UUID id, String principalId) {
        write(v, "shelf.share.revoke", id.toString(), c -> {
            Shelf s = visibleNow(c, v, id);
            if (!canEdit(c, v, s) && !s.owner().equals(v.principal())) {
                throw ShelfException.forbidden("Only an editor of this shelf may end its shares.");
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE shelf_shares SET tx_to = now() WHERE shelf_id = ? AND principal_id = ? AND tx_to IS NULL")) {
                ps.setObject(1, id);
                ps.setString(2, principalId);
                if (ps.executeUpdate() == 0) {
                    throw new ShelfException(ShelfException.Kind.NOT_FOUND, principalId + " has no share in this shelf.");
                }
            }
            return id;
        }, (c, x) -> null);
    }

    /**
     * Expires one Study Table if it is due ({@code shelf.expire} work): its version closes and its shares end; nothing is deleted. False when it
     * is not due (its expiry moved) or already closed.
     */
    public boolean expire(UUID id) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                ShelfVersions.lockShelf(c, id);       // the Shelf before its versions, as every writer
                boolean due;
                try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM shelf_versions v JOIN shelves s USING (shelf_id) WHERE v.shelf_id = ? "
                        + "AND s.kind = 'STUDY_TABLE' AND v.tx_to IS NULL AND v.state IN ('ACTIVE', 'PENDING') AND v.expires_at <= now() FOR UPDATE OF v")) {
                    ps.setObject(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        due = rs.next();
                    }
                }
                if (due) {
                    close(c, id);
                    audit(c, "system", null, "shelf.expire", id.toString(), "ALLOWED", null);
                }
                c.commit();
                return due;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the Study Table could not be expired", e);
        }
    }

    /** Expires every Study Table that is due (a sweep beside the queued work, so a lost queue row never keeps one open). */
    public int expireDue() {
        List<UUID> due = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT DISTINCT v.shelf_id FROM shelf_versions v JOIN shelves s "
                + "USING (shelf_id) WHERE s.kind = 'STUDY_TABLE' AND v.tx_to IS NULL AND v.state IN ('ACTIVE', 'PENDING') AND v.expires_at <= now()");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                due.add(rs.getObject(1, UUID.class));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the Study Tables could not be read", e);
        }
        int n = 0;
        for (UUID id : due) {
            n += expire(id) ? 1 : 0;
        }
        return n;
    }

    /**
     * The state a share change would alter, as SHA-256 hex, for the {@code shelf.share} handler's basis: the open versions, shares and member
     * nodes of the Shelf.
     */
    public String basis(Connection c, UUID id) throws SQLException {
        StringBuilder sb = new StringBuilder();
        for (String q : List.of(
                "SELECT version || ':' || state || ':' || tx_from FROM shelf_versions WHERE shelf_id = ? AND tx_to IS NULL ORDER BY 1",
                "SELECT principal_id || ':' || role FROM shelf_shares WHERE shelf_id = ? AND tx_to IS NULL ORDER BY 1",
                "SELECT node_id || ':' || effect FROM shelf_members WHERE shelf_id = ? AND tx_to IS NULL ORDER BY 1")) {
            try (PreparedStatement ps = c.prepareStatement(q)) {
                ps.setObject(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        sb.append(rs.getString(1)).append('\n');
                    }
                }
            }
            sb.append("--\n");
        }
        return ShelfRule.sha256(sb.toString());
    }

    // ---- re-homing and publishing ------------------------------------------------------------------------------------------------------

    /** A live Shelf's facts, for a maker-checker handler's description: never for a caller's own answer. */
    public record Facts(String kind, CallNumber home, String owner, String name) {
    }

    /** The facts of a live Shelf, or null when there is none (retired, expired or never made). */
    public Facts facts(Connection c, UUID id) throws SQLException {
        Shelf s = shelf(c, id);
        if (s == null || !live(c, id)) {
            return null;
        }
        return new Facts(s.kind(), s.home(), s.owner(), current(c, id).name());
    }

    /**
     * Whether the caller may propose to give a Shelf a new home ({@code rehome}: an editor of a homed Shelf who may make one at the new home)
     * or to make their own Study Table a homed Shelf ({@code publish}: its owner, who reads that home; the approver is the curator there).
     * Writes nothing; refuses as every other door does. Agents propose neither.
     */
    public void checkMove(Viewer v, UUID id, boolean publish, CallNumber home) {
        read(v, publish ? "shelf.publish.propose" : "shelf.rehome.propose", id, c -> {
            Shelf s = visibleNow(c, v, id);
            if (v.agent()) {
                throw ShelfException.forbidden("An agent may not move or publish a Shelf.");
            }
            if (publish) {
                if (!s.kind().equals("STUDY_TABLE")) {
                    throw ShelfException.invalid("Only a Study Table is published.");
                }
                if (!s.owner().equals(v.principal())) {
                    throw ShelfException.forbidden("Only its owner may publish a Study Table.");
                }
            } else {
                if (!s.kind().equals("SHELF")) {
                    throw ShelfException.invalid("A Study Table is published, not re-homed.");
                }
                if (!v.curate().covers(s.home())) {
                    throw ShelfException.forbidden("Re-homing a Shelf needs content.curate at its home.");
                }
            }
            Node n = node(c, v, home);
            if (!n.type().equals("LIBRARY") && !n.type().equals("WING")) {
                throw ShelfException.invalid("A Shelf's home is a Library or a Wing.");
            }
            if (!publish) {
                if (home.equals(s.home())) {
                    throw ShelfException.invalid("The Shelf is already homed there.");
                }
                if (!v.permits().holds(ShelfVocabulary.CREATE, home) || !v.curate().covers(home)) {
                    throw ShelfException.forbidden("Making a Shelf at " + home + " needs shelf.create and content.curate there.");
                }
            }
            return null;
        });
    }

    /**
     * Applies an approved re-home or publish in the approval's own transaction: a new homed Shelf with the same owner, name, members and rule
     * that names the one it replaces, which is retired with its shares. A rule starts again as PENDING with its own backfill. Returns the new
     * id; refuses with IllegalStateException (one sentence) when the old one is gone.
     */
    public UUID applyMove(Connection c, UUID id, CallNumber home, String proposer, UUID changeId) throws SQLException {
        Shelf s = shelf(c, id);
        if (s != null) {
            ShelfVersions.lockShelf(c, id);
        }
        if (s == null || !live(c, id)) {
            throw new IllegalStateException("There is no shelf " + id + ".");
        }
        Version cur = current(c, id);
        if (cur.rule() != null) {
            // before the shelves and shelf_members inserts take key-share locks on the home and the member nodes (see create)
            rootsShared(c);
        }
        UUID homeId;
        try (PreparedStatement ps = c.prepareStatement("SELECT node_id FROM library_nodes WHERE ltree_path = ?::ltree AND node_type IN ('LIBRARY', 'WING')")) {
            ps.setString(1, home.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("The new home is no longer a Library or a Wing.");
                }
                homeId = rs.getObject(1, UUID.class);
            }
        }
        UUID next;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelves (kind, home_node_id, owner, created_by, replaces) VALUES ('SHELF', ?, ?, ?, ?) "
                + "RETURNING shelf_id")) {
            ps.setObject(1, homeId);
            ps.setString(2, s.owner());
            ps.setString(3, proposer);
            ps.setObject(4, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                next = rs.getObject(1, UUID.class);
            }
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_members (shelf_id, node_id, effect, pinned_card, added_by) "
                + "SELECT ?, node_id, effect, pinned_card, added_by FROM shelf_members WHERE shelf_id = ? AND tx_to IS NULL "
                + "AND (valid_to IS NULL OR valid_to > now())")) {
            ps.setObject(1, next);
            ps.setObject(2, id);
            ps.executeUpdate();
        }
        close(c, id);
        if (cur.rule() == null) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_versions (shelf_id, version, name, description, mode, state, active_from, "
                    + "created_by) VALUES (?, 1, ?, ?, 'STATIC', 'ACTIVE', now(), ?)")) {
                ps.setObject(1, next);
                ps.setString(2, cur.name());
                ps.setString(3, cur.description());
                ps.setString(4, proposer);
                ps.executeUpdate();
            }
        } else {
            ShelfRule rule = ShelfRule.parse(cur.rule());
            pending(c, next, 1, cur.name(), cur.description(), cur.mode(), rule, RuleSql.compile(rule, types, List.of()), proposer);
        }
        audit(c, proposer, null, s.kind().equals("STUDY_TABLE") ? "shelf.publish" : "shelf.rehome", id.toString(), "ALLOWED",
                "{\"changeId\": \"" + changeId + "\", \"newShelfId\": \"" + next + "\"}");
        return next;
    }

    // ---- visibility ------------------------------------------------------------------------------------------------------------------

    /** The Shelf, when the viewer sees it now; otherwise the one 404. */
    private Shelf visibleNow(Connection c, Viewer v, UUID id) throws SQLException {
        Shelf s = shelf(c, id);
        if (s == null) {
            // the same reads as for a Shelf the viewer cannot see, so a missing id answers in the same steps
            live(c, id);
            share(c, id, v.principal());
            throw ShelfException.noShelf(id);
        }
        if (!visibleNow(c, v, s)) {
            throw ShelfException.noShelf(id);
        }
        return s;
    }

    /**
     * Who sees a live Shelf: for a homed SHELF, a reader of its home; otherwise (and for a Study Table only so) its owner, its current shares
     * (directly or through a group) and, for an agent's own Study Table, the agent's sponsor. An agent sees it only if it and every person behind
     * it do. An expired or retired Shelf is seen by nobody now.
     */
    private boolean visibleNow(Connection c, Viewer v, Shelf s) throws SQLException {
        if (v.holdsNothing()) {
            return false;
        }
        if (!live(c, s.id())) {
            share(c, s.id(), v.principal());       // the reads of a live hidden Shelf and of a missing id: "was once a Shelf" takes no fewer steps
            return false;
        }
        if (s.kind().equals("SHELF") && s.home() != null && v.read().covers(s.home())) {
            return true;
        }
        for (String who : v.everyone()) {
            if (!who.equals(s.owner()) && !who.equals(s.ownerSponsor()) && share(c, s.id(), who) == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * The Shelf, when the viewer may read it as of {@code knownAt}: a live one as {@link #visibleNow}; one expired or retired since, by its
     * owner and by auditors only (owner decision 4), and only as of a time it was open.
     */
    private Shelf visibleAt(Connection c, Viewer v, UUID id, Instant knownAt) throws SQLException {
        Shelf s = shelf(c, id);
        if (v.holdsNothing()) {
            throw ShelfException.noShelf(id);
        }
        if (s == null) {
            // the same reads as for a live Shelf the viewer cannot see (live, then visibleNow's live and share), so a missing id answers
            // members, resolve and every shelf= door in the same steps as a hidden one
            live(c, id);
            live(c, id);
            share(c, id, v.principal());
            throw ShelfException.noShelf(id);
        }
        if (live(c, id)) {
            if (!visibleNow(c, v, s)) {
                throw ShelfException.noShelf(id);
            }
            return s;
        }
        boolean keeps = (!v.agent() && s.owner().equals(v.principal())) || (v.auditor() && !v.agent());
        if (!keeps || !knownAt.isBefore(Instant.now())) {
            // the remaining reads of a missing id (live, share), so a retired or expired Shelf answers in the same steps
            live(c, id);
            share(c, id, v.principal());
            throw ShelfException.noShelf(id);
        }
        return s;
    }

    private boolean canEdit(Connection c, Viewer v, Shelf s) throws SQLException {
        if (v.agent()) {
            return s.kind().equals("STUDY_TABLE") && s.owner().equals(v.principal());
        }
        if (s.kind().equals("SHELF") && s.home() != null && v.curate().covers(s.home())) {
            return true;
        }
        return (s.kind().equals("STUDY_TABLE") && s.owner().equals(v.principal())) || "EDIT".equals(share(c, s.id(), v.principal()));
    }

    private Shelf editable(Connection c, Viewer v, UUID id) throws SQLException {
        Shelf s = visibleNow(c, v, id);
        if (!canEdit(c, v, s)) {
            throw ShelfException.forbidden(v.agent() ? "An agent may only fill its own Study Tables." : "Editing this shelf needs content.curate at its home or an EDIT share.");
        }
        return s;
    }

    private static void noAgentRules(Viewer v) {
        if (v.agent()) {
            throw ShelfException.forbidden("An agent may not write a Shelf rule.");
        }
    }

    /** The principal's current share (VIEW or EDIT, EDIT winning), directly or through a group it is in now; null for none. */
    private static String share(Connection c, UUID shelf, String who) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT bool_or(sh.role = 'EDIT') FROM shelf_shares sh WHERE sh.shelf_id = ? AND sh.tx_to IS NULL "
                + "AND sh.valid_from <= now() AND (sh.valid_to IS NULL OR sh.valid_to > now()) AND (sh.principal_id = ? OR EXISTS (SELECT 1 FROM group_members g "
                + "WHERE g.group_id = sh.principal_id AND g.member_id = ? AND g.tx_to IS NULL AND g.valid_from <= now() AND (g.valid_to IS NULL OR g.valid_to > now())))")) {
            ps.setObject(1, shelf);
            ps.setString(2, who);
            ps.setString(3, who);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                Object edit = rs.getObject(1);
                return edit == null ? null : (Boolean) edit ? "EDIT" : "VIEW";
            }
        }
    }

    /** A Shelf with an open ACTIVE or PENDING version that has not expired. */
    private static boolean live(Connection c, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM shelf_versions WHERE shelf_id = ? AND tx_to IS NULL AND state IN ('ACTIVE', 'PENDING') "
                + "AND (expires_at IS NULL OR expires_at > now()) AND valid_from <= now() AND (valid_to IS NULL OR valid_to > now())")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    // ---- rows ------------------------------------------------------------------------------------------------------------------------

    private static Shelf shelf(Connection c, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT s.kind, s.home_node_id, h.ltree_path::text, h.rdn_types, s.owner, p.sponsor, s.created_at "
                + "FROM shelves s LEFT JOIN library_nodes h ON h.node_id = s.home_node_id LEFT JOIN principals p ON p.principal_id = s.owner AND p.kind = 'AGENT' "
                + "WHERE s.shelf_id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                CallNumber home = rs.getString(3) == null ? null : CallNumber.fromLtree(rs.getString(3), List.of((String[]) rs.getArray(4).getArray()));
                return new Shelf(id, rs.getString(1), rs.getObject(2, UUID.class), home, rs.getString(5), rs.getString(6), rs.getTimestamp(7).toInstant());
            }
        }
    }

    /** The version open now: the PENDING one when there is one (its name is the newest), else the ACTIVE one. */
    private static Version current(Connection c, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT version, name, description, mode, rule::text, array_to_string(compiled_for, ' '), expires_at, state, tx_from "
                + "FROM shelf_versions WHERE shelf_id = ? AND tx_to IS NULL AND state IN ('ACTIVE', 'PENDING') ORDER BY state DESC LIMIT 1")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw ShelfException.noShelf(id);
                }
                return version(rs);
            }
        }
    }

    private static Version version(ResultSet rs) throws SQLException {
        Timestamp exp = rs.getTimestamp(7);
        return new Version(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                exp == null ? null : exp.toInstant(), rs.getString(8), rs.getTimestamp(9).toInstant());
    }

    /** What a member read reads at (validAt, knownAt): the ACTIVE version then, or, before the first rule is built, the PENDING one's mode. */
    private static MembershipSql.Target target(Connection c, Shelf s, Instant va, Instant ka) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT version, mode, state FROM shelf_versions WHERE shelf_id = ? AND state IN ('ACTIVE', 'PENDING') "
                + "AND tx_from <= ? AND (tx_to IS NULL OR tx_to > ?) AND valid_from <= ? AND (valid_to IS NULL OR valid_to > ?) AND (expires_at IS NULL OR expires_at > ?) "
                + "ORDER BY state LIMIT 1")) {
            Timestamp k = Timestamp.from(ka), a = Timestamp.from(va);
            ps.setObject(1, s.id());
            ps.setTimestamp(2, k);
            ps.setTimestamp(3, k);
            ps.setTimestamp(4, a);
            ps.setTimestamp(5, a);
            ps.setTimestamp(6, k);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw ShelfException.noShelf(s.id());
                }
                return new MembershipSql.Target(s.id(), rs.getString(3).equals("ACTIVE") ? rs.getInt(1) : null, rs.getString(2));
            }
        }
    }

    private ShelfView view(Connection c, Viewer v, Shelf s) throws SQLException {
        Version cur = current(c, s.id());
        boolean settled;
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM shelf_versions WHERE shelf_id = ? AND tx_to IS NULL AND state = 'PENDING'")) {
            ps.setObject(1, s.id());
            try (ResultSet rs = ps.executeQuery()) {
                settled = !rs.next();
            }
        }
        boolean editor = canEdit(c, v, s);
        String rule = null;
        List<StaticNode> nodes = null;
        if (editor) {
            nodes = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT n.ltree_path::text, n.rdn_types, m.effect, pc.version_num FROM shelf_members m "
                    + "JOIN library_nodes n ON n.node_id = m.node_id LEFT JOIN catalog_cards pc ON pc.card_id = m.pinned_card WHERE m.shelf_id = ? AND m.tx_to IS NULL "
                    + "AND m.valid_from <= now() AND (m.valid_to IS NULL OR m.valid_to > now()) ORDER BY n.ltree_path, m.effect")) {
                ps.setObject(1, s.id());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        CallNumber cn = CallNumber.fromLtree(rs.getString(1), List.of((String[]) rs.getArray(2).getArray()));
                        if (v.read().covers(cn)) {         // an editor never learns the name of a node they cannot read
                            nodes.add(new StaticNode(cn.toString(), rs.getString(3), (Integer) rs.getObject(4)));
                        }
                    }
                }
            }
            if (cur.rule() != null) {
                ShelfRule r = ShelfRule.parse(cur.rule());
                List<CallNumber> named = new ArrayList<>();
                for (UUID n : ShelfRule.nodeIds(r)) {
                    named.add(callNumberOf(c, n));
                }
                if (named.stream().allMatch(n -> n != null && v.read().covers(n))) {
                    Map<UUID, CallNumber> names = new LinkedHashMap<>();
                    for (UUID n : ShelfRule.nodeIds(r)) {
                        names.put(n, callNumberOf(c, n));
                    }
                    rule = ShelfRule.display(r, names::get);
                }
            }
        }
        String home = s.home() != null && v.read().covers(s.home()) ? s.home().toString() : null;
        return new ShelfView(s.id(), s.kind(), home, s.owner(), cur.name(), cur.description(), cur.mode(), settled ? "ACTIVE" : "PENDING", cur.version(),
                cur.expiresAt(), editor, rule, nodes, etagOf(c, s.id()));
    }

    /** The node the viewer reads, by Call Number; a missing node and one the viewer cannot read are the same 404. */
    record Node(UUID id, CallNumber callNumber, String path, String type) {
    }

    private static Node node(Connection c, Viewer v, CallNumber cn) throws SQLException {
        if (cn == null) {
            throw ShelfException.invalid("A node is named by its Call Number.");
        }
        // looked up before the scope is asked, so a hidden node and a missing one answer in the same steps
        try (PreparedStatement ps = c.prepareStatement("SELECT node_id, ltree_path::text, node_type FROM library_nodes WHERE ltree_path = ?::ltree")) {
            ps.setString(1, cn.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !v.read().covers(cn)) {
                    throw ShelfException.noNode(cn);
                }
                return new Node(rs.getObject(1, UUID.class), cn, rs.getString(2), rs.getString(3));
            }
        }
    }

    private static CallNumber callNumberOf(Connection c, UUID node) {
        try (PreparedStatement ps = c.prepareStatement("SELECT ltree_path::text, rdn_types FROM library_nodes WHERE node_id = ?")) {
            ps.setObject(1, node);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? CallNumber.fromLtree(rs.getString(1), List.of((String[]) rs.getArray(2).getArray())) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the Directory could not be read", e);
        }
    }

    /** Every under node resolved to its id, each readable by the author (else the same 404 as a missing node). */
    private static ShelfRule resolveRule(Connection c, Viewer v, ShelfRule r) throws SQLException {
        List<ShelfException> refused = new ArrayList<>();
        ShelfRule out = ShelfRule.mapNodes(r, ref -> {
            try {
                if (ref.id() != null) {
                    CallNumber cn = callNumberOf(c, ref.id());
                    if (cn == null || !v.read().covers(cn)) {
                        throw ShelfException.noNode(ref.id());
                    }
                    return new ShelfRule.NodeRef(cn, ref.id());
                }
                return new ShelfRule.NodeRef(ref.callNumber(), node(c, v, ref.callNumber()).id());
            } catch (ShelfException e) {
                refused.add(e);
                return ref;
            } catch (SQLException e) {
                throw new IllegalStateException("the Directory could not be read", e);
            }
        });
        if (!refused.isEmpty()) {
            throw refused.getFirst();
        }
        return out;
    }

    /** The Edition of a Volume a caller may pin: their current one, or any readable one if they may read history. */
    private static UUID pinnable(Connection c, Viewer v, Node n, int editionNo) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT cc.card_id, cc.card_id = " + ReaderSql.editionNow("cc.volume_node_id")
                + ", edition_readable(cc.card_id, now()) FROM catalog_cards cc WHERE cc.volume_node_id = ? AND cc.version_num = ?")) {
            ps.setObject(1, n.id());
            ps.setInt(2, editionNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && (rs.getBoolean(2) || (rs.getBoolean(3) && v.curate().covers(n.callNumber())))) {
                    return rs.getObject(1, UUID.class);
                }
            }
        }
        throw new ShelfException(ShelfException.Kind.NOT_FOUND, "There is no Edition " + editionNo + " of " + n.callNumber() + ".");
    }

    private static void principal(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM principals WHERE principal_id = ? AND active")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ShelfException(ShelfException.Kind.NOT_FOUND, "There is no principal " + id + ".");
                }
            }
        }
    }

    /** Every node the Shelf names now: its rule's under nodes and its member nodes. */
    private static List<CallNumber> referenced(Connection c, UUID id) throws SQLException {
        List<UUID> ids = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT rule::text FROM shelf_versions WHERE shelf_id = ? AND tx_to IS NULL AND state IN ('ACTIVE', 'PENDING') "
                + "AND rule IS NOT NULL")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.addAll(ShelfRule.nodeIds(ShelfRule.parse(rs.getString(1))));
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT node_id FROM shelf_members WHERE shelf_id = ? AND tx_to IS NULL")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getObject(1, UUID.class));
                }
            }
        }
        List<CallNumber> out = new ArrayList<>();
        for (UUID n : ids.stream().distinct().toList()) {
            CallNumber cn = callNumberOf(c, n);
            if (cn != null) {
                out.add(cn);
            }
        }
        return out;
    }

    private List<UUID> candidates(Connection c, Viewer v, String kind, String underPath, UUID after, int n) throws SQLException {
        String sql = "SELECT s.shelf_id FROM shelves s LEFT JOIN library_nodes h ON h.node_id = s.home_node_id LEFT JOIN principals p ON p.principal_id = s.owner "
                + "WHERE s.kind IN ('SHELF', 'STUDY_TABLE') AND (?::text IS NULL OR s.kind = ?) AND (?::uuid IS NULL OR s.shelf_id > ?) "
                + (underPath == null ? "" : "AND h.ltree_path <@ " + NodeScope.lit(underPath) + " ")
                + "AND EXISTS (SELECT 1 FROM shelf_versions sv WHERE sv.shelf_id = s.shelf_id AND sv.tx_to IS NULL AND sv.state IN ('ACTIVE', 'PENDING')) "
                + "AND ((s.kind = 'SHELF' AND h.ltree_path IS NOT NULL AND " + v.read().sql("h.ltree_path") + ") OR s.owner = ? OR p.sponsor = ? "
                + "OR EXISTS (SELECT 1 FROM shelf_shares sh WHERE sh.shelf_id = s.shelf_id AND sh.tx_to IS NULL AND (sh.principal_id = ? OR EXISTS ("
                + "SELECT 1 FROM group_members g WHERE g.group_id = sh.principal_id AND g.member_id = ? AND g.tx_to IS NULL)))) ORDER BY s.shelf_id LIMIT ?";
        List<UUID> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, kind);
            ps.setString(2, kind);
            ps.setObject(3, after);
            ps.setObject(4, after);
            ps.setString(5, v.principal());
            ps.setString(6, v.principal());
            ps.setString(7, v.principal());
            ps.setString(8, v.principal());
            ps.setInt(9, n);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getObject(1, UUID.class));
                }
            }
        }
        return out;
    }

    // ---- version writes --------------------------------------------------------------------------------------------------------------

    /** A rule version: PENDING, its roots, its backfill row and its queue row, in the caller's transaction. */
    static void pending(Connection c, UUID id, int version, String name, String description, String mode, ShelfRule rule, RuleSql.Compiled k,
            String by) throws SQLException {
        String canonical = ShelfRule.canonical(rule);
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_versions (shelf_id, version, name, description, mode, rule, rule_sha256, compiled_for, "
                + "state, created_by) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, 'PENDING', ?)")) {
            ps.setObject(1, id);
            ps.setInt(2, version);
            ps.setString(3, name);
            ps.setString(4, description);
            ps.setString(5, mode);
            ps.setString(6, canonical);
            ps.setString(7, ShelfRule.sha256(canonical));
            ps.setArray(8, c.createArrayOf("text", k.compiledFor().toArray()));
            ps.setString(9, by);
            ps.executeUpdate();
        }
        // shared with every other rule, exclusive against a node move (PgStacks.move): the paths read below are the ones a move running now
        // leaves, or the move sees these rows and moves them
        rootsShared(c);
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_rule_roots (shelf_id, version, root_node_id, root_path) "
                + "SELECT ?, ?, node_id, ltree_path FROM library_nodes WHERE node_id = ANY (?::uuid[])")) {
            ps.setObject(1, id);
            ps.setInt(2, version);
            ps.setArray(3, c.createArrayOf("uuid", k.roots().toArray()));
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_backfills (shelf_id, version, upper_card_no) "
                + "SELECT ?, ?, COALESCE(max(card_no), 0) FROM catalog_cards")) {
            ps.setObject(1, id);
            ps.setInt(2, version);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload) VALUES (?, ?, jsonb_build_object('shelfId', ?::text, "
                + "'version', ?::int))")) {
            ps.setString(1, ShelfVocabulary.BACKFILL_WORK);
            ps.setString(2, id.toString());
            ps.setString(3, id.toString());
            ps.setInt(4, version);
            ps.executeUpdate();
        }
    }

    /**
     * The rule roots' lock, shared (PgStacks.move takes it exclusive before it changes a path). Taken before the transaction takes any
     * key-share lock on a library_nodes row; taking it again later in the same transaction is harmless.
     */
    private static void rootsShared(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock_shared(hashtext('suci.shelf-roots'))")) {
            ps.execute();
        }
    }

    static int nextVersion(Connection c, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(max(version), 0) + 1 FROM shelf_versions WHERE shelf_id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** Closes every open version (abandoning a backfill) and every share. */
    private static void close(Connection c, UUID id) throws SQLException {
        ShelfVersions.lockShelf(c, id);
        ShelfVersions.abandon(c, id);
        try (PreparedStatement ps = c.prepareStatement("UPDATE shelf_versions SET tx_to = now() WHERE shelf_id = ? AND tx_to IS NULL AND state IN ('ACTIVE', 'PENDING')")) {
            ps.setObject(1, id);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE shelf_shares SET tx_to = now() WHERE shelf_id = ? AND tx_to IS NULL")) {
            ps.setObject(1, id);
            ps.executeUpdate();
        }
    }

    private static void writeShare(Connection c, UUID id, String principal, String role, String by, UUID changeId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE shelf_shares SET tx_to = now() WHERE shelf_id = ? AND principal_id = ? AND tx_to IS NULL")) {
            ps.setObject(1, id);
            ps.setString(2, principal);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO shelf_shares (shelf_id, principal_id, role, shared_by, change_id) VALUES (?, ?, ?, ?, ?)")) {
            ps.setObject(1, id);
            ps.setString(2, principal);
            ps.setString(3, role);
            ps.setString(4, by);
            ps.setObject(5, changeId);
            ps.executeUpdate();
        }
    }

    /** The installation's dynamic rules stay under the cap; a transaction lock makes two new rules count one after the other. */
    private static void ruleCap(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtext('suci.shelf-rule-cap'))")) {
            ps.executeQuery().close();
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT count(DISTINCT shelf_id) FROM shelf_versions WHERE tx_to IS NULL AND state IN ('ACTIVE', 'PENDING') "
                + "AND rule IS NOT NULL")) {
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (rs.getInt(1) >= MAX_RULES) {
                    throw ShelfException.invalid("This installation already has the most dynamic rules it allows, " + MAX_RULES + ".");
                }
            }
        }
    }

    private static String etagOf(Connection c, UUID id) throws SQLException {
        StringBuilder sb = new StringBuilder(id.toString());
        try (PreparedStatement ps = c.prepareStatement("SELECT version || ':' || state || ':' || tx_from FROM shelf_versions WHERE shelf_id = ? AND tx_to IS NULL "
                + "AND state IN ('ACTIVE', 'PENDING') ORDER BY 1")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sb.append('|').append(rs.getString(1));
                }
            }
        }
        return "\"" + ShelfRule.sha256(sb.toString()).substring(0, 20) + "\"";
    }

    private static void etag(Connection c, UUID id, String ifMatch) throws SQLException {
        ShelfVersions.lockShelf(c, id);
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM shelf_versions WHERE shelf_id = ? AND tx_to IS NULL FOR UPDATE")) {
            ps.setObject(1, id);
            ps.executeQuery().close();
        }
        if (ifMatch != null && !ifMatch.equals(etagOf(c, id))) {
            throw new ShelfException(ShelfException.Kind.CONFLICT, "The shelf changed since it was read.");
        }
    }

    // ---- small checks ------------------------------------------------------------------------------------------------------------------

    private static String name(String name) {
        String n = name == null ? "" : name.strip();
        if (n.isEmpty() || n.length() > 200) {
            throw ShelfException.invalid("A shelf's name is 1 to 200 characters.");
        }
        return n;
    }

    private static String description(String d) {
        if (d != null && d.length() > 4000) {
            throw ShelfException.invalid("A shelf's description is at most 4,000 characters.");
        }
        return d;
    }

    private static String encodeCursor(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeCursor(String cursor) {
        try {
            String path = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            NodeScope.lit(path);
            return path;
        } catch (IllegalArgumentException e) {
            throw ShelfException.invalid("The cursor is not valid.");
        }
    }

    private static UUID uuidCursor(String cursor) {
        try {
            return UUID.fromString(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw ShelfException.invalid("The cursor is not valid.");
        }
    }

    // ---- transactions and the audit line -----------------------------------------------------------------------------------------------

    @FunctionalInterface
    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    @FunctionalInterface
    interface After<T, R> {
        R run(Connection c, T done) throws SQLException;
    }

    /** A read in one repeatable-read snapshot, so the version it resolves and the members it reads agree. */
    private <T> T read(Viewer v, String action, Object target, Work<T> w) {
        String t = target == null ? null : target.toString();
        T out;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setReadOnly(true);
            try {
                out = w.run(c);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setReadOnly(false);
                c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                c.setAutoCommit(true);
            }
        } catch (ShelfException e) {
            refused(v, action, t, e);
            throw e;
        } catch (SQLException | RuntimeException e) {
            failed(v, action, t);
            throw e instanceof RuntimeException r ? r : new IllegalStateException("the shelf could not be read", e);
        }
        auditAlone(v.principal(), v.onBehalfOf(), action, t, "ALLOWED");
        return out;
    }

    /** A change and its ALLOWED audit line in one transaction; {@code then} builds the answer after it commits. */
    <T, R> R write(Viewer v, String action, String target, Work<T> w, After<T, R> then) {
        return write(v, action, done -> action, target, w, then);
    }

    /**
     * As above, the ALLOWED line's action chosen from what the change returned ({@code refusedAction} for a refusal, when nothing was
     * returned). Once the change has committed with its ALLOWED line, a failure building the answer writes no second line: the change
     * happened, and its one line says so.
     */
    <T, R> R write(Viewer v, String refusedAction, java.util.function.Function<T, String> action, String target, Work<T> w, After<T, R> then) {
        T done;
        String t = target;
        boolean committed = false;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                done = w.run(c);
                if (t == null && done instanceof UUID u) {
                    t = u.toString();
                }
                audit(c, v.principal(), v.onBehalfOf(), action.apply(done), t, "ALLOWED", null);
                c.commit();
                committed = true;
            } catch (SQLException e) {
                c.rollback();
                throw translate(e);
            } catch (RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
            return then.run(c, done);
        } catch (ShelfException e) {
            if (!committed) {
                refused(v, refusedAction, t, e);
            }
            throw e;
        } catch (SQLException | RuntimeException e) {
            if (!committed) {
                failed(v, refusedAction, t);
            }
            throw e instanceof RuntimeException r ? r : new IllegalStateException("the shelf could not be written", e);
        }
    }

    /** A schema refusal (a CHECK or a trigger) as one sentence. */
    static RuntimeException translate(SQLException e) {
        String state = e.getSQLState();
        String msg = Objects.toString(e.getMessage(), "");
        if (("23514".equals(state) || "23505".equals(state)) && msg.contains("suci: ")) {
            String s = msg.substring(msg.indexOf("suci: ") + 6).lines().findFirst().orElse("").strip();
            if (s.isEmpty()) {
                return ShelfException.invalid("The shelf breaks a rule of the schema.");
            }
            return ShelfException.invalid(Character.toUpperCase(s.charAt(0)) + s.substring(1) + (s.endsWith(".") ? "" : "."));
        }
        if ("23505".equals(state)) {
            return new ShelfException(ShelfException.Kind.CONFLICT, "Someone else changed this shelf at the same time; try again.");
        }
        return new IllegalStateException("the shelf could not be written", e);
    }

    private void refused(Viewer v, String action, String target, ShelfException e) {
        boolean denied = e.kind() == ShelfException.Kind.NOT_FOUND || e.kind() == ShelfException.Kind.FORBIDDEN;
        auditAlone(v.principal(), v.onBehalfOf(), action, target, denied ? "DENIED" : "FAILED");
    }

    private void failed(Viewer v, String action, String target) {
        try {
            auditAlone(v.principal(), v.onBehalfOf(), action, target, "FAILED");
        } catch (RuntimeException ignored) {
            // the first failure is the one to report
        }
    }

    private void auditAlone(String who, String onBehalfOf, String action, String target, String outcome) {
        try (Connection c = ds.getConnection()) {
            audit(c, who, onBehalfOf, action, target, outcome, null);
        } catch (SQLException e) {
            throw new IllegalStateException("the audit log refused a line", e);
        }
    }

    private void audit(Connection c, String who, String onBehalfOf, String action, String target, String outcome, String detailJson) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, on_behalf_of, action, target, outcome, detail, node_id) "
                + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)")) {
            ps.setString(1, who);
            ps.setString(2, onBehalfOf);
            ps.setString(3, action);
            ps.setString(4, target);
            ps.setString(5, outcome);
            ps.setString(6, detailJson);
            ps.setString(7, nodeId);
            ps.executeUpdate();
        }
    }
}
