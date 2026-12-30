// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import static com.ash.suci.records.walls.Barriers.exec;

import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.FlatJson;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import com.ash.suci.records.RecordsSettings;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.ReviewOutcome;
import com.ash.suci.records.Sealed;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@link BreakGlass} on PostgreSQL (S17 §2, owner decision 4, ruling 2). A grant is a row the scope query reads as an ALLOW of READ at one
 * node while live ({@code PgAccessControl} folds it in before the walls are taken out, so it never crosses one); there is no other read path.
 * APPROVED: requested with breakglass.request over the node and a sealed reason, opened by the {@code breakglass.open} change a holder of
 * breakglass.approve who is not the requester approves. EMERGENCY: refused while {@code suci.break-glass.emergency} is off (the default);
 * on, it opens at once and the review task is made in the same transaction (the schema refuses a second while one is unreviewed). Reads under
 * a grant are marked with its id on their audit lines ({@code PgAudit}); {@link #readUnder} lists them for the review. Stateless.
 */
public final class PgBreakGlass implements BreakGlass {

    public static final String NO_GRANT = "There is no such break-glass grant.";
    static final String CHANGE_REASON = "A break-glass read was asked for; its reason is sealed.";
    static final String EMERGENCY_OFF = "Emergency break-glass is off.";

    private final Barriers b;
    private final PgAdminChanges changes;
    private final RecordsSettings settings;

    public PgBreakGlass(Barriers barriers, PgAdminChanges changes, RecordsSettings settings) {
        this.b = barriers;
        this.changes = changes;
        this.settings = settings;
    }

    /** Whether the node at {@code path} is behind a wall {@code person} is outside of, now. */
    static boolean walled(Connection c, String person, String path) throws SQLException {
        return Barriers.exists(c, "SELECT 1 FROM walled_paths(?::text, now(), now()) w WHERE w.ltree_path @> ?::ltree", person, path);
    }

    static String reasonAad(UUID grant) {
        return "suci-break-glass/reason/" + grant;
    }

    static String noteAad(UUID grant) {
        return "suci-break-glass/note/" + grant;
    }

    @Override
    public UUID request(CallNumber node, String reason, BreakGlassMode mode, String actor) {
        String why = Barriers.sentence(reason, "The reason");
        BreakGlassMode m = mode == null ? BreakGlassMode.APPROVED : mode;
        return b.act(RecordsVocabulary.AUDIT_BREAKGLASS_OPEN, node == null ? null : node.toString(), actor, c -> {
            if (!Barriers.person(c, actor)) {
                throw new RecordsException(Kind.REFUSED, "Only a person may break the glass.");
            }
            // a node behind a wall the person is outside of is the missing node (S17 review B3): break-glass never names a wall
            Barriers.Node n = node == null ? null : Barriers.node(c, node);
            if (n == null || !Barriers.holds(c, actor, RecordsVocabulary.BREAKGLASS_REQUEST, n.path()) || walled(c, actor, n.path())) {
                throw new RecordsException(Kind.MISSING, PgWalls.NO_NODE);
            }
            // the setting is told only to someone who may ask (review L5w)
            if (m == BreakGlassMode.EMERGENCY && !settings.emergency()) {
                throw new RecordsException(Kind.REFUSED, EMERGENCY_OFF);
            }
            UUID grant = UUID.randomUUID();
            Sealed sealed = b.seal(c, reasonAad(grant), why);
            if (m == BreakGlassMode.EMERGENCY) {
                exec(c, "INSERT INTO break_glass_grants (grant_id, principal_id, node_id, reason_enc, key_enc, mode, expires_at) "
                        + "VALUES (?, ?, ?, ?, ?, 'EMERGENCY', now() + make_interval(hours => ?))", grant, actor, n.id(), sealed.enc(), sealed.keyEnc(),
                        settings.breakGlassHours());
                // every compliance officer is asked in the same transaction: one task for whoever holds breakglass.review
                exec(c, "INSERT INTO tasks (kind, subject_id, by_permission, due_at) SELECT ?, ?, ?, expires_at FROM break_glass_grants WHERE grant_id = ?",
                        RecordsVocabulary.TASK_BREAKGLASS_REVIEW, grant, RecordsVocabulary.BREAKGLASS_REVIEW, grant);
                b.audit(c, actor, RecordsVocabulary.AUDIT_BREAKGLASS_OPEN, grant.toString(), "ALLOWED", "EMERGENCY");
                return grant;
            }
            String payload = FlatJson.object("grant", FlatJson.quote(grant.toString()), "node", FlatJson.quote(n.callNumber().toString()),
                    "person", FlatJson.quote(actor), "hours", Integer.toString(settings.breakGlassHours()),
                    "reasonEnc", FlatJson.quote(Barriers.b64(sealed.enc())), "keyEnc", FlatJson.quote(Barriers.b64(sealed.keyEnc())));
            return PgWalls.propose(changes, c, RecordsVocabulary.CHANGE_BREAKGLASS_OPEN, payload, CHANGE_REASON, actor, PgWalls.NO_NODE);
        });
    }

    @Override
    public void close(UUID grant, String actor) {
        b.act(RecordsVocabulary.AUDIT_BREAKGLASS_CLOSE, String.valueOf(grant), actor, c -> {
            BreakGlassGrant g = load(c, grant);
            if (g == null || !(actor.equals(g.principalId()) || Barriers.holds(c, actor, RecordsVocabulary.BREAKGLASS_APPROVE, "")
                    || Barriers.holds(c, actor, RecordsVocabulary.BREAKGLASS_REVIEW, ""))) {
                throw new RecordsException(Kind.MISSING, NO_GRANT);
            }
            int n = exec(c, "UPDATE break_glass_grants SET closed_at = now(), closed_by = ? WHERE grant_id = ? AND closed_at IS NULL AND expires_at > now()",
                    actor, grant);
            if (n != 1) {
                throw new RecordsException(Kind.REFUSED, "This break-glass grant has already ended.");
            }
            b.audit(c, actor, RecordsVocabulary.AUDIT_BREAKGLASS_CLOSE, grant.toString(), "ALLOWED", null);
            return null;
        });
    }

    @Override
    public void review(UUID grant, ReviewOutcome outcome, String sentence, String actor) {
        if (outcome == null) {
            throw new RecordsException(Kind.INVALID, "The outcome is JUSTIFIED or NOT_JUSTIFIED.");
        }
        String note = Barriers.sentence(sentence, "The review");
        b.act(RecordsVocabulary.AUDIT_BREAKGLASS_REVIEW, String.valueOf(grant), actor, c -> {
            BreakGlassGrant g = load(c, grant);
            if (g == null || !Barriers.holds(c, actor, RecordsVocabulary.BREAKGLASS_REVIEW, "")) {
                throw new RecordsException(Kind.MISSING, NO_GRANT);
            }
            Review.check(c, g.reviewedAt() != null, g.ends(), g.principalId(), g.changeId(), actor, "break-glass grant");
            byte[] enc = b.sealUnder(c, Barriers.bytes(c, "SELECT key_enc FROM break_glass_grants WHERE grant_id = ?", grant), noteAad(grant), note);
            exec(c, "UPDATE break_glass_grants SET reviewed_by = ?, reviewed_at = now(), outcome = ?, note_enc = ? WHERE grant_id = ? AND reviewed_at IS NULL",
                    actor, outcome.name(), enc, grant);
            Review.closeTasks(b, c, RecordsVocabulary.TASK_BREAKGLASS_REVIEW, grant, note, actor);
            b.audit(c, actor, RecordsVocabulary.AUDIT_BREAKGLASS_REVIEW, grant.toString(), "ALLOWED", RecordsVocabulary.TASK_BREAKGLASS_REVIEW);
            return null;
        });
    }

    @Override
    public List<CallNumber> readUnder(UUID grant, String actor) {
        return b.read(c -> {
            BreakGlassGrant g = load(c, grant);
            if (g == null || !reviewer(c, g, actor)) {
                throw new RecordsException(Kind.MISSING, NO_GRANT);
            }
            // the lines in the grant's hours that carry its id, by the mark alone: an agent of the person reads under it too (review B5);
            // PgAudit marks only reads the grant alone allowed, and a search or Librarian line carries the id with no Call Number
            return Barriers.strings(c, "SELECT DISTINCT detail->>'callNumber' FROM audit_log WHERE at >= ? AND at <= ? "
                    + "AND detail->>'breakGlass' = ? AND detail->>'callNumber' IS NOT NULL ORDER BY 1", Barriers.ts(g.openedAt()), Barriers.ts(g.ends()), grant.toString())
                    .stream().map(CallNumber::parse).toList();
        });
    }

    @Override
    public List<BreakGlassGrant> unreviewed(String actor) {
        return b.read(c -> {
            if (!Barriers.holds(c, actor, RecordsVocabulary.BREAKGLASS_REVIEW, "") && !Barriers.holds(c, actor, "ripple.oversee", "")) {
                return List.of();
            }
            return list(c, "WHERE g.reviewed_at IS NULL AND LEAST(g.expires_at, COALESCE(g.closed_at, g.expires_at)) <= now() "
                    + "ORDER BY g.expires_at, g.grant_id LIMIT 500");
        });
    }

    @Override
    public List<BreakGlassGrant> mine(String actor) {
        return b.read(c -> list(c, "WHERE g.principal_id = ? AND g.opened_at <= now() AND g.expires_at > now() AND g.closed_at IS NULL ORDER BY g.expires_at",
                actor));
    }

    @Override
    public String reason(UUID id, String actor) {
        return b.read(c -> {
            BreakGlassGrant g = load(c, id);
            if (g != null) {
                if (!reviewer(c, g, actor)) {
                    throw new RecordsException(Kind.MISSING, NO_GRANT);
                }
                try (PreparedStatement ps = c.prepareStatement("SELECT reason_enc, key_enc FROM break_glass_grants WHERE grant_id = ?")) {
                    ps.setObject(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        return b.open(c, reasonAad(id), rs.getBytes(1), rs.getBytes(2));
                    }
                }
            }
            Map<String, Object> p = Review.pending(c, id, RecordsVocabulary.CHANGE_BREAKGLASS_OPEN);
            if (p == null || Review.samePerson(c, actor, FlatJson.text(p, "person"))
                    || !Barriers.holds(c, actor, RecordsVocabulary.BREAKGLASS_APPROVE, CallNumber.parse(FlatJson.text(p, "node")).ltree())) {
                throw new RecordsException(Kind.MISSING, NO_GRANT);
            }
            UUID grant = UUID.fromString(FlatJson.text(p, "grant"));
            return b.open(c, reasonAad(grant), Barriers.unb64(FlatJson.text(p, "reasonEnc")), Barriers.unb64(FlatJson.text(p, "keyEnc")));
        });
    }

    /** A reviewer of the grant: holds breakglass.review (or audit.read) and is neither its person nor its approver. */
    private static boolean reviewer(Connection c, BreakGlassGrant g, String actor) throws SQLException {
        if (!Barriers.holds(c, actor, RecordsVocabulary.BREAKGLASS_REVIEW, "") && !Barriers.holds(c, actor, RecordsVocabulary.AUDIT_READ, "")) {
            return false;
        }
        String approver = g.changeId() == null ? null
                : Barriers.strings(c, "SELECT decided_by FROM admin_changes WHERE change_id = ?", g.changeId()).stream().findFirst().orElse(null);
        return !Review.samePerson(c, actor, g.principalId()) && !Review.samePerson(c, actor, approver);
    }

    // ------------------------------------------------------------------------------------------------------------------------- reading

    private static final String SELECT = "SELECT g.grant_id, g.principal_id, n.call_number, g.mode, g.opened_at, g.expires_at, g.closed_at, g.closed_by, "
            + "g.change_id, g.reviewed_by, g.reviewed_at, g.outcome FROM break_glass_grants g JOIN library_nodes n ON n.node_id = g.node_id ";

    static BreakGlassGrant load(Connection c, UUID grant) throws SQLException {
        if (grant == null) {
            return null;
        }
        List<BreakGlassGrant> l = list(c, "WHERE g.grant_id = ?", grant);
        return l.isEmpty() ? null : l.get(0);
    }

    private static List<BreakGlassGrant> list(Connection c, String where, Object... args) throws SQLException {
        List<BreakGlassGrant> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(SELECT + where)) {
            Barriers.bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new BreakGlassGrant(rs.getObject(1, UUID.class), rs.getString(2), CallNumber.parse(rs.getString(3)),
                            BreakGlassMode.valueOf(rs.getString(4)), Barriers.instant(rs, 5), Barriers.instant(rs, 6), Barriers.instant(rs, 7),
                            rs.getString(8), rs.getObject(9, UUID.class), rs.getString(10), Barriers.instant(rs, 11),
                            rs.getString(12) == null ? null : ReviewOutcome.valueOf(rs.getString(12))));
                }
            }
        }
        return out;
    }
}
