// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.records.RecordsSettings;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.store.Digest;
import com.ash.suci.records.store.Payload;
import com.ash.suci.records.store.RecordsStore;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code dsar.open} (S17 §6): a second person opens a proposed case, which then lives {@code suci.dsar.case-days} and queues its search (work
 * kind dsar.search). Proposed with dsar.manage over the installation, approved with change.approve (a compliance officer); the proposer never
 * opens their own case (four eyes, and same_person for an agent's sponsor), and the approver must first have read the names and reason at the
 * case's subject door (an audited {@code subject.read}: S17 review B1p, ruling 5). The change carries the case id only: its reason and summary are
 * fixed sentences, because the subject and the officer's reason stay sealed on the case. Stateless.
 */
public final class DsarChanges implements ChangeHandler {

    /** The reason every dsar.open change carries, in place of the officer's (which is sealed with the subject). */
    public static final String REASON = "A data subject access request; its subject and reason are sealed on the case.";

    private final RecordsStore store;
    private final RecordsSettings settings;

    public DsarChanges(RecordsStore store, RecordsSettings settings) {
        this.store = store;
        this.settings = settings;
    }

    @Override
    public String kind() {
        return RecordsVocabulary.CHANGE_DSAR_OPEN;
    }

    @Override
    public String proposePermission() {
        return RecordsVocabulary.DSAR_MANAGE;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        caseId(payloadJson);
        return null;
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.empty();
    }

    /** Read before the case row is written (the case carries this change's id), so it says only what the payload says. */
    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        UUID id = caseId(payloadJson);
        return new Description("Open data subject access request case " + id + " for " + settings.dsarCaseDays() + " days.",
                "{\"before\":{\"state\":\"PROPOSED\"},\"after\":{\"state\":\"OPEN\"}}");
    }

    /** The case id alone: whether the case can still be opened is decided in {@link #apply}, under the row's lock. */
    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        return Digest.sha256(RecordsVocabulary.CHANGE_DSAR_OPEN + "|" + caseId(payloadJson));
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        UUID id = caseId(payloadJson);
        record Row(String state, String openedBy, UUID changeId) {
        }
        List<Row> rows = RecordsStore.rows(c, "SELECT state, opened_by, change_id FROM dsar_cases WHERE case_id = ? FOR UPDATE",
                rs -> new Row(rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class)), id);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("there is no such case");
        }
        Row r = rows.getFirst();
        Applying a = ChangeHandler.applying(c);
        if (!a.changeId().equals(r.changeId())) {
            throw new IllegalStateException("this change does not open that case");
        }
        if (!"PROPOSED".equals(r.state())) {
            throw new IllegalStateException("the case is no longer waiting to be opened");
        }
        if (RecordsStore.samePerson(c, r.openedBy(), approver)) {
            throw new IllegalStateException("the person who proposed a case never opens it");
        }
        // the approval is not blind (S17 review B1p, ruling 5): the approver has read what is searched for, at the case's subject door
        if (!RecordsStore.exists(c, "SELECT 1 FROM audit_log WHERE action = ? AND target = ? AND principal_id = ? AND outcome = 'ALLOWED' "
                + "AND detail ->> 'kind' = ?", RecordsVocabulary.AUDIT_DSAR, id.toString(), approver, PgDsarCases.SUBJECT_READ)) {
            throw new IllegalStateException("read the case's names and reason before opening it");
        }
        RecordsStore.exec(c, "UPDATE dsar_cases SET state = 'OPEN', opened_at = now(), expires_at = now() + make_interval(days => ?) WHERE case_id = ?",
                settings.dsarCaseDays(), id);
        RecordsStore.exec(c, "INSERT INTO work_queue (kind, partition_key, payload) VALUES (?, ?, jsonb_build_object('case', ?::text))",
                RecordsVocabulary.WORK_DSAR_SEARCH, id.toString(), id.toString());
        store.audit(c, approver, RecordsVocabulary.AUDIT_DSAR, id.toString(), "ALLOWED", "open");
    }

    static UUID caseId(String payloadJson) {
        try {
            return UUID.fromString(Payload.need(Payload.read(payloadJson), "case"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("there is no such case");
        }
    }
}
