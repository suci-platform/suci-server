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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@link Crossings} on PostgreSQL (S17 §1, owner decision 3). A crossing counts only while live, read by the scope query (walled_paths), so
 * nothing ends it but the clock or an early end. Its reason is sealed at the proposal, bound to the crossing's id chosen then, and travels in
 * the change's payload; the change store's own reason column says only that a reason is sealed. Stateless.
 */
public final class PgCrossings implements Crossings {

    public static final String NO_CROSSING = "There is no such crossing.";
    static final String CHANGE_REASON = "A crossing of a wall was asked for; its reason is sealed.";

    private final Barriers b;
    private final PgAdminChanges changes;
    private final RecordsSettings settings;

    public PgCrossings(Barriers barriers, PgAdminChanges changes, RecordsSettings settings) {
        this.b = barriers;
        this.changes = changes;
        this.settings = settings;
    }

    static String reasonAad(UUID crossing) {
        return "suci-wall-crossing/reason/" + crossing;
    }

    static String noteAad(UUID crossing) {
        return "suci-wall-crossing/note/" + crossing;
    }

    @Override
    public UUID propose(UUID wall, String person, Duration length, String reason, String actor) {
        if (length == null || length.isNegative() || length.isZero() || length.compareTo(settings.crossingMax()) > 0) {
            throw new RecordsException(Kind.INVALID, "A crossing lasts at most " + settings.crossingMaxDays() + " days.");
        }
        String why = Barriers.sentence(reason, "The reason");
        return b.act(RecordsVocabulary.AUDIT_WALL_CROSS, String.valueOf(wall), actor, c -> {
            if (!PgWalls.manages(c, wall, actor)) {
                throw new RecordsException(Kind.MISSING, PgWalls.NO_WALL);
            }
            if (!"OPEN".equals(PgWalls.state(c, wall))) {
                throw new RecordsException(Kind.REFUSED, "The wall is closed.");
            }
            if (!Barriers.person(c, person)) {
                throw new RecordsException(Kind.INVALID, "Only a person may cross a wall.");
            }
            UUID crossing = UUID.randomUUID();
            Sealed sealed = b.seal(c, reasonAad(crossing), why);
            CallNumber scope = Barriers.common(PgWalls.nodes(c, wall));
            String payload = FlatJson.object("wall", FlatJson.quote(wall.toString()), "scope", FlatJson.quote(scope == null ? null : scope.toString()),
                    "person", FlatJson.quote(person), "crossing", FlatJson.quote(crossing.toString()), "seconds", Long.toString(length.toSeconds()),
                    "reasonEnc", FlatJson.quote(Barriers.b64(sealed.enc())), "keyEnc", FlatJson.quote(Barriers.b64(sealed.keyEnc())));
            return PgWalls.propose(changes, c, RecordsVocabulary.CHANGE_WALL_CROSS, payload, CHANGE_REASON, actor, PgWalls.NO_WALL);
        });
    }

    @Override
    public void end(UUID crossing, String actor) {
        b.act(RecordsVocabulary.AUDIT_WALL_CROSS_END, String.valueOf(crossing), actor, c -> {
            Crossing x = load(c, crossing);
            if (x == null || !(actor.equals(x.principalId()) || PgWalls.manages(c, x.wallId(), actor)
                    || Barriers.holds(c, actor, RecordsVocabulary.WALL_CROSS_APPROVE, ""))) {
                throw new RecordsException(Kind.MISSING, NO_CROSSING);
            }
            int n = exec(c, "UPDATE wall_crossings SET ended_at = now(), ended_by = ? WHERE crossing_id = ? AND ended_at IS NULL AND expires_at > now()",
                    actor, crossing);
            if (n != 1) {
                throw new RecordsException(Kind.REFUSED, "This crossing has already ended.");
            }
            b.audit(c, actor, RecordsVocabulary.AUDIT_WALL_CROSS_END, crossing.toString(), "ALLOWED", null);
            return null;
        });
    }

    @Override
    public void review(UUID crossing, ReviewOutcome outcome, String sentence, String actor) {
        if (outcome == null) {
            throw new RecordsException(Kind.INVALID, "The outcome is JUSTIFIED or NOT_JUSTIFIED.");
        }
        String note = Barriers.sentence(sentence, "The review");
        b.act(RecordsVocabulary.AUDIT_BREAKGLASS_REVIEW, String.valueOf(crossing), actor, c -> {
            Crossing x = load(c, crossing);
            if (x == null || !Barriers.holds(c, actor, RecordsVocabulary.BREAKGLASS_REVIEW, "")) {
                throw new RecordsException(Kind.MISSING, NO_CROSSING);
            }
            Review.check(c, x.reviewedAt() != null, x.ends(), x.principalId(), x.changeId(), actor, "crossing");
            // the note is sealed under the row's own data key (the one its reason is under), bound to the crossing as a note
            byte[] enc = b.sealUnder(c, Barriers.bytes(c, "SELECT key_enc FROM wall_crossings WHERE crossing_id = ?", crossing), noteAad(crossing), note);
            exec(c, "UPDATE wall_crossings SET reviewed_by = ?, reviewed_at = now(), outcome = ?, note_enc = ? WHERE crossing_id = ? AND reviewed_at IS NULL",
                    actor, outcome.name(), enc, crossing);
            Review.closeTasks(b, c, RecordsVocabulary.TASK_CROSSING_REVIEW, crossing, note, actor);
            b.audit(c, actor, RecordsVocabulary.AUDIT_BREAKGLASS_REVIEW, crossing.toString(), "ALLOWED", RecordsVocabulary.TASK_CROSSING_REVIEW);
            return null;
        });
    }

    @Override
    public List<Crossing> unreviewed(String actor) {
        return b.read(c -> {
            if (!Barriers.holds(c, actor, RecordsVocabulary.BREAKGLASS_REVIEW, "") && !Barriers.holds(c, actor, "ripple.oversee", "")) {
                return List.of();
            }
            return list(c, "WHERE reviewed_at IS NULL AND LEAST(expires_at, COALESCE(ended_at, expires_at)) <= now() ORDER BY expires_at, crossing_id LIMIT 500");
        });
    }

    @Override
    public List<Crossing> mine(String actor) {
        return b.read(c -> list(c, "WHERE principal_id = ? AND valid_from <= now() AND expires_at > now() AND ended_at IS NULL ORDER BY expires_at", actor));
    }

    @Override
    public String reason(UUID id, String actor) {
        return b.read(c -> {
            Crossing x = load(c, id);
            if (x != null) {
                if (!Barriers.holds(c, actor, RecordsVocabulary.BREAKGLASS_REVIEW, "") || Review.samePerson(c, actor, x.principalId())) {
                    throw new RecordsException(Kind.MISSING, NO_CROSSING);
                }
                try (PreparedStatement ps = c.prepareStatement("SELECT reason_enc, key_enc FROM wall_crossings WHERE crossing_id = ?")) {
                    ps.setObject(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        return b.open(c, reasonAad(id), rs.getBytes(1), rs.getBytes(2));
                    }
                }
            }
            Map<String, Object> p = Review.pending(c, id, RecordsVocabulary.CHANGE_WALL_CROSS);
            String scope = p == null ? null : FlatJson.text(p, "scope");
            if (p == null || !Barriers.holds(c, actor, RecordsVocabulary.WALL_CROSS_APPROVE, scope == null ? "" : CallNumber.parse(scope).ltree())) {
                throw new RecordsException(Kind.MISSING, NO_CROSSING);
            }
            UUID crossing = UUID.fromString(FlatJson.text(p, "crossing"));
            return b.open(c, reasonAad(crossing), Barriers.unb64(FlatJson.text(p, "reasonEnc")), Barriers.unb64(FlatJson.text(p, "keyEnc")));
        });
    }

    // ------------------------------------------------------------------------------------------------------------------------- reading

    private static final String SELECT = "SELECT crossing_id, wall_id, principal_id, valid_from, expires_at, change_id, ended_at, ended_by, reviewed_by, "
            + "reviewed_at, outcome FROM wall_crossings ";

    static Crossing load(Connection c, UUID crossing) throws SQLException {
        if (crossing == null) {
            return null;
        }
        List<Crossing> l = list(c, "WHERE crossing_id = ?", crossing);
        return l.isEmpty() ? null : l.get(0);
    }

    private static List<Crossing> list(Connection c, String where, Object... args) throws SQLException {
        List<Crossing> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(SELECT + where)) {
            Barriers.bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Crossing(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), Barriers.instant(rs, 4),
                            Barriers.instant(rs, 5), rs.getObject(6, UUID.class), Barriers.instant(rs, 7), rs.getString(8), rs.getString(9),
                            Barriers.instant(rs, 10), rs.getString(11) == null ? null : ReviewOutcome.valueOf(rs.getString(11))));
                }
            }
        }
        return out;
    }
}
