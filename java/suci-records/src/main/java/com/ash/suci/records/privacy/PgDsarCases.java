// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import static com.ash.suci.records.store.RecordsStore.exec;
import static com.ash.suci.records.store.RecordsStore.exists;
import static com.ash.suci.records.store.RecordsStore.holds;
import static com.ash.suci.records.store.RecordsStore.rows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Permission;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.Sealed;
import com.ash.suci.records.store.Payload;
import com.ash.suci.records.store.RecordsStore;
import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * DSAR cases in PostgreSQL (S17 §6, owner decision 5, ruling 4).
 *
 * <ul>
 * <li>A holder of dsar.manage over the installation (a person: an agent gets no DSAR) proposes a case with the subject's names and identifiers
 * and an optional reason, both sealed on the case (the case's note); the dsar.open change carries only the case id and fixed sentences, so
 * no subject identifier reaches the change store, an audit line or a log. A second person opens it ({@link DsarChanges}).</li>
 * <li>The officer sees every place the subject is named (Call Number, Edition, kind), walls included. Whether the words may be read is the
 * officer's own scope now ({@link DsarHit#readable}): the words themselves come only from the ordinary Edition read, which applies that scope
 * again. Outside it, the search made a dsar.review task for the Volume's owner or curators.</li>
 * <li>A hit is reviewed once: by the officer where their scope reads it, or by an assignee of the open dsar.review task of that case and
 * Edition who reads the document now. A reviewer sees that Edition's hits and the identifiers, nothing of other hits ({@link #task}).</li>
 * <li>Anyone without dsar.manage hears of a case exactly what a missing case answers ({@link #NO_CASE}): the 404, never a 403.</li>
 * </ul>
 * Keeps only final configuration.
 */
public final class PgDsarCases implements DsarCases {

    public static final String NO_CASE = "There is no such case.";
    public static final String NO_HIT = "There is no such hit.";
    public static final String CLOSED = "This case is closed.";
    static final String SELECT_CASE = "SELECT case_id, state, opened_by, proposed_at, opened_at, expires_at, closed_at FROM dsar_cases";
    static final String SELECT_HIT = "SELECT h.hit_id, h.case_id, h.card_id, n.call_number, cc.version_num, h.kind, h.ref_tier, h.ref_ordinal, h.ref_quad, "
            + "h.ref_answer, h.ref_audit, h.review FROM dsar_hits h LEFT JOIN catalog_cards cc ON cc.card_id = h.card_id "
            + "LEFT JOIN library_nodes n ON n.node_id = cc.volume_node_id";
    static final String ORDER_HITS = " ORDER BY n.call_number NULLS LAST, cc.version_num, h.kind, h.ref_tier, h.ref_ordinal, h.ref_answer, h.ref_audit, h.hit_id";

    private final RecordsStore store;
    private final PgAdminChanges changes;
    private final AccessControl access;

    public PgDsarCases(RecordsStore store, PgAdminChanges changes, AccessControl access) {
        this.store = store;
        this.changes = changes;
        this.access = access;
    }

    @Override
    public Proposal propose(List<String> namesAndIdentifiers, String reason, String actor) {
        Subject subject = new Subject(Subject.reason(reason), Subject.names(namesAndIdentifiers));
        UUID id = UUID.randomUUID();
        return store.act(RecordsVocabulary.AUDIT_DSAR, id.toString(), actor, c -> {
            if (!holds(c, actor, RecordsVocabulary.DSAR_MANAGE, "")) {
                throw new RecordsException(Kind.MISSING, NO_CASE);
            }
            UUID change;
            try {
                change = changes.propose(c, RecordsVocabulary.CHANGE_DSAR_OPEN, Payload.of("case", id.toString()), DsarChanges.REASON, actor);
            } catch (PgAdminChanges.Refusal e) {
                throw new RecordsException(e.status() == 404 || e.status() == 403 ? Kind.MISSING : e.status() == 400 ? Kind.INVALID : Kind.REFUSED,
                        e.status() == 404 || e.status() == 403 ? NO_CASE : sentence(e.getMessage()));
            }
            Sealed s = store.seal(c, Subject.aad(id), subject.write());
            exec(c, "INSERT INTO dsar_cases (case_id, subject_enc, key_enc, opened_by, change_id) VALUES (?, ?, ?, ?, ?)", id, s.enc(), s.keyEnc(), actor, change);
            store.audit(c, actor, RecordsVocabulary.AUDIT_DSAR, id.toString(), "ALLOWED", "propose");
            return new Proposal(id, change);
        });
    }

    @Override
    public Optional<DsarCase> read(UUID caseId, String actor) {
        if (caseId == null) {
            return Optional.empty();
        }
        return store.read(c -> {
            if (!holds(c, actor, RecordsVocabulary.DSAR_MANAGE, "")) {
                return Optional.<DsarCase>empty();
            }
            List<DsarCase> out = rows(c, SELECT_CASE + " WHERE case_id = ?", PgDsarCases::caseRow, caseId);
            return out.isEmpty() ? Optional.<DsarCase>empty() : Optional.of(out.getFirst());
        });
    }

    @Override
    public List<DsarCase> cases(String actor) {
        return store.read(c -> holds(c, actor, RecordsVocabulary.DSAR_MANAGE, "")
                ? rows(c, SELECT_CASE + " ORDER BY proposed_at DESC, case_id", PgDsarCases::caseRow)
                : List.<DsarCase>of());
    }

    /** Whether {@code actor} may read cases at all (dsar.manage over the installation). */
    public boolean mayRead(String actor) {
        return store.read(c -> holds(c, actor, RecordsVocabulary.DSAR_MANAGE, ""));
    }

    @Override
    public List<DsarHit> hits(UUID caseId, String actor) {
        return store.read(c -> {
            if (caseId == null || !holds(c, actor, RecordsVocabulary.DSAR_MANAGE, "") || !exists(c, "SELECT 1 FROM dsar_cases WHERE case_id = ?", caseId)) {
                throw new RecordsException(Kind.MISSING, NO_CASE);
            }
            CardScope scope = access.scope(actor, Permission.READ, AsOf.now());
            return rows(c, SELECT_HIT + " WHERE h.case_id = ?" + ORDER_HITS, rs -> hitRow(rs, scope), caseId);
        });
    }

    @Override
    public void review(UUID hit, HitReview review, String actor) {
        review(null, hit, review, actor);
    }

    /** {@link #review(UUID, HitReview, String)} of a hit that must belong to {@code caseId} (a door's path names both); null: any case. */
    public void review(UUID caseId, UUID hit, HitReview review, String actor) {
        if (review == null || review == HitReview.PENDING) {
            throw new RecordsException(Kind.INVALID, "A hit is reviewed INCLUDED or EXCLUDED.");
        }
        store.act(RecordsVocabulary.AUDIT_DSAR, String.valueOf(hit), actor, c -> {
            record Row(UUID caseId, UUID card, String review, String state, boolean live, String callNumber) {
            }
            List<Row> found = hit == null ? List.of() : rows(c, "SELECT h.case_id, h.card_id, h.review, cs.state, cs.expires_at > now(), n.call_number FROM dsar_hits h "
                    + "JOIN dsar_cases cs ON cs.case_id = h.case_id LEFT JOIN catalog_cards cc ON cc.card_id = h.card_id "
                    + "LEFT JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE h.hit_id = ? AND (?::uuid IS NULL OR h.case_id = ?::uuid) FOR UPDATE OF h",
                    rs -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4), rs.getBoolean(5), rs.getString(6)),
                    hit, caseId, caseId);
            if (found.isEmpty()) {
                throw new RecordsException(Kind.MISSING, NO_HIT);
            }
            Row r = found.getFirst();
            CallNumber volume = r.callNumber() == null ? null : CallNumber.parse(r.callNumber());
            boolean officer = holds(c, actor, RecordsVocabulary.DSAR_MANAGE, "") && volume != null && reads(actor, volume);
            boolean reviewer = !officer && volume != null && reviewer(c, r.caseId(), r.card(), actor, volume);
            if (!officer && !reviewer) {
                throw new RecordsException(Kind.MISSING, NO_HIT);
            }
            if (!("OPEN".equals(r.state()) || "SEARCHED".equals(r.state())) || !r.live()) {
                throw new RecordsException(Kind.REFUSED, CLOSED);
            }
            if (!"PENDING".equals(r.review())) {
                throw new RecordsException(Kind.REFUSED, "This hit is already reviewed.");
            }
            exec(c, "UPDATE dsar_hits SET review = ?, reviewed_by = ?, reviewed_at = now() WHERE hit_id = ?", review.name(), actor, hit);
            // the Edition's review task is done once none of its hits in this case waits
            if (!exists(c, "SELECT 1 FROM dsar_hits WHERE case_id = ? AND card_id = ? AND review = 'PENDING'", r.caseId(), r.card())) {
                for (String task : RecordsStore.strings(c, "SELECT task_id FROM tasks WHERE kind = ? AND subject_id = ? AND card_id = ? AND state = 'OPEN'",
                        RecordsVocabulary.TASK_DSAR_REVIEW, r.caseId(), r.card())) {
                    store.closeTask(c, UUID.fromString(task), actor, "DONE", "Every hit of this case in this Edition is reviewed.");
                }
            }
            store.audit(c, actor, RecordsVocabulary.AUDIT_DSAR, r.caseId().toString(), "ALLOWED", "review." + review.name());
            return null;
        });
    }

    @Override
    public Optional<ReviewTask> task(UUID task, String actor) {
        if (task == null) {
            return Optional.empty();
        }
        Optional<ReviewTask> out = store.read(c -> {
            record Row(UUID caseId, UUID card, String principal, String group, String permission, String path, String callNumber, int edition, String state,
                    boolean live, byte[] enc, byte[] key) {
            }
            List<Row> found = rows(c, "SELECT t.subject_id, t.card_id, t.assignee_principal, t.assignee_group, t.by_permission, n.ltree_path::text, n.call_number, "
                    + "cc.version_num, cs.state, cs.expires_at > now(), cs.subject_enc, cs.key_enc FROM tasks t JOIN library_nodes n ON n.node_id = t.node_id "
                    + "JOIN catalog_cards cc ON cc.card_id = t.card_id JOIN dsar_cases cs ON cs.case_id = t.subject_id "
                    + "WHERE t.task_id = ? AND t.kind = ? AND t.state = 'OPEN'",
                    rs -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                            rs.getString(7), rs.getInt(8), rs.getString(9), rs.getBoolean(10), rs.getBytes(11), rs.getBytes(12)),
                    task, RecordsVocabulary.TASK_DSAR_REVIEW);
            if (found.isEmpty()) {
                return Optional.<ReviewTask>empty();
            }
            Row r = found.getFirst();
            CallNumber volume = CallNumber.parse(r.callNumber());
            if (!assigned(c, actor, r.principal(), r.group(), r.permission(), r.path()) || !reads(actor, volume)
                    || !("OPEN".equals(r.state()) || "SEARCHED".equals(r.state())) || !r.live()) {
                return Optional.<ReviewTask>empty();
            }
            Subject subject = Subject.read(store.open(c, Subject.aad(r.caseId()), r.enc(), r.key()));
            CardScope scope = access.scope(actor, Permission.READ, AsOf.now());
            List<DsarHit> hits = rows(c, SELECT_HIT + " WHERE h.case_id = ? AND h.card_id = ?" + ORDER_HITS, rs -> hitRow(rs, scope), r.caseId(), r.card());
            return Optional.of(new ReviewTask(task, r.caseId(), r.card(), volume, r.edition(), subject.names(), hits));
        });
        // opening the identifiers is itself a read worth a line: the case and who, never what
        out.ifPresent(t -> store.alone(actor, RecordsVocabulary.AUDIT_DSAR, t.caseId().toString(), "ALLOWED"));
        return out;
    }

    @Override
    public void close(UUID caseId, String actor) {
        store.act(RecordsVocabulary.AUDIT_DSAR, String.valueOf(caseId), actor, c -> {
            String state = caseId == null || !holds(c, actor, RecordsVocabulary.DSAR_MANAGE, "") ? null
                    : RecordsStore.one(c, "SELECT state FROM dsar_cases WHERE case_id = ? FOR UPDATE", caseId);
            if (state == null) {
                throw new RecordsException(Kind.MISSING, NO_CASE);
            }
            if ("CLOSED".equals(state)) {
                throw new RecordsException(Kind.REFUSED, "This case is already closed.");
            }
            exec(c, "UPDATE dsar_cases SET state = 'CLOSED', closed_at = now() WHERE case_id = ?", caseId);
            for (String task : RecordsStore.strings(c, "SELECT task_id FROM tasks WHERE kind = ? AND subject_id = ? AND state = 'OPEN'",
                    RecordsVocabulary.TASK_DSAR_REVIEW, caseId)) {
                store.closeTask(c, UUID.fromString(task), actor, "DISMISSED", "The case was closed.");
            }
            store.audit(c, actor, RecordsVocabulary.AUDIT_DSAR, caseId.toString(), "ALLOWED", "close");
            return null;
        });
    }

    // ------------------------------------------------------------------------------------------------------------------------ helpers

    /** Whether the principal reads the Volume now, by the one scope every door uses (walls, crossings and break-glass included). */
    private boolean reads(String principal, CallNumber volume) {
        return access.scope(principal, Permission.READ, AsOf.now()).covers(volume);
    }

    /**
     * Whether {@code actor} reviews this case's hits in this Edition: an assignee of its open dsar.review task (the person, a member of the
     * group, or a holder of the permission at the Volume) who reads the Volume now.
     */
    private boolean reviewer(Connection c, UUID caseId, UUID card, String actor, CallNumber volume) throws SQLException {
        record Assignee(String principal, String group, String permission, String path) {
        }
        List<Assignee> tasks = rows(c, "SELECT t.assignee_principal, t.assignee_group, t.by_permission, n.ltree_path::text FROM tasks t "
                + "JOIN library_nodes n ON n.node_id = t.node_id WHERE t.kind = ? AND t.subject_id = ? AND t.card_id = ? AND t.state = 'OPEN'",
                rs -> new Assignee(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)), RecordsVocabulary.TASK_DSAR_REVIEW, caseId, card);
        for (Assignee a : tasks) {
            if (assigned(c, actor, a.principal(), a.group(), a.permission(), a.path())) {
                return reads(actor, volume);
            }
        }
        return false;
    }

    /** Whether a task's assignee is {@code actor}: the person named, a member of the group named (now), or a holder of the permission there. */
    static boolean assigned(Connection c, String actor, String principal, String group, String permission, String path) throws SQLException {
        if (!RecordsStore.person(c, actor)) {
            return false;
        }
        if (principal != null) {
            return principal.equals(actor);
        }
        if (group != null) {
            return exists(c, "WITH RECURSIVE ids(id, depth) AS (SELECT ?::text, 0 UNION SELECT gm.group_id, ids.depth + 1 FROM group_members gm "
                    + "JOIN ids ON gm.member_id = ids.id WHERE gm.valid_from <= now() AND (gm.valid_to IS NULL OR gm.valid_to > now()) AND gm.tx_to IS NULL "
                    + "AND ids.depth < 16) SELECT 1 FROM ids WHERE id = ?", actor, group);
        }
        return permission != null && holds(c, actor, permission, path);
    }

    static DsarCase caseRow(ResultSet rs) throws SQLException {
        return new DsarCase(rs.getObject(1, UUID.class), DsarState.valueOf(rs.getString(2)), rs.getString(3), RecordsStore.instant(rs, 4),
                RecordsStore.instant(rs, 5), RecordsStore.instant(rs, 6), RecordsStore.instant(rs, 7));
    }

    /** One hit as {@link #SELECT_HIT} reads it; readable when {@code scope} covers its Volume. */
    static DsarHit hitRow(ResultSet rs, CardScope scope) throws SQLException {
        String cn = rs.getString(4);
        CallNumber volume = cn == null ? null : CallNumber.parse(cn);
        Integer edition = rs.getObject(5) == null ? null : rs.getInt(5);
        Integer tier = rs.getObject(7) == null ? null : rs.getInt(7);
        Integer ordinal = rs.getObject(8) == null ? null : rs.getInt(8);
        long[] quad = null;
        Array a = rs.getArray(9);
        if (a != null) {
            Object[] parts = (Object[]) a.getArray();
            quad = new long[parts.length];
            for (int i = 0; i < parts.length; i++) {
                quad[i] = ((Number) parts[i]).longValue();
            }
        }
        Long audit = rs.getObject(11) == null ? null : rs.getLong(11);
        return new DsarHit(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), volume, edition, HitKind.valueOf(rs.getString(6)),
                tier, ordinal, quad, rs.getObject(10, UUID.class), audit, HitReview.valueOf(rs.getString(12)), volume != null && scope.covers(volume));
    }

    static String sentence(String m) {
        String s = m == null || m.isBlank() ? "The change could not be proposed" : m.strip();
        s = Character.toUpperCase(s.charAt(0)) + s.substring(1);
        return s.endsWith(".") ? s : s + ".";
    }
}
