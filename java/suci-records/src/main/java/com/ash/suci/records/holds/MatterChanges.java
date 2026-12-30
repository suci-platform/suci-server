// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.holds;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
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
 * {@code matter.release} (S17 §3): what loosens waits for a second person. Proposed and approved with hold.manage over the whole
 * installation; the approver releases the matter, and the release carries the change (records_change_check: an approved change of its kind,
 * already APPROVED by the change store before this runs). The Editions it alone held hear UNHELD; its custodians' open notices are closed.
 * Stateless.
 */
public final class MatterChanges implements ChangeHandler {

    private final RecordsStore store;

    public MatterChanges(RecordsStore store) {
        this.store = store;
    }

    @Override
    public String kind() {
        return RecordsVocabulary.CHANGE_MATTER_RELEASE;
    }

    @Override
    public String proposePermission() {
        return RecordsVocabulary.HOLD_MANAGE;
    }

    @Override
    public String approvePermission() {
        return RecordsVocabulary.HOLD_MANAGE;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        matter(payloadJson);
        return null;
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.empty();
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        String code = code(c, matter(payloadJson));
        return new Description("Release legal matter " + code + ".", "{\"before\":{\"state\":\"OPEN\"},\"after\":{\"state\":\"RELEASED\"}}");
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        UUID m = matter(payloadJson);
        String state = RecordsStore.one(c, "SELECT state FROM legal_matters WHERE matter_id = ?", m);
        if (state == null) {
            throw new IllegalArgumentException("there is no such matter");
        }
        List<String> scopes = RecordsStore.strings(c, "SELECT scope_id::text FROM matter_scopes WHERE matter_id = ? AND tx_to IS NULL ORDER BY 1", m);
        return Digest.sha256(m + "|" + state + "|" + String.join(",", scopes));
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        UUID m = matter(payloadJson);
        Applying a = ChangeHandler.applying(c);
        if (RecordsStore.exec(c, "UPDATE legal_matters SET state = 'RELEASED', released_at = now(), released_by = ?, change_id = ? WHERE matter_id = ? AND state = 'OPEN'",
                approver, a.changeId(), m) != 1) {
            throw new IllegalStateException("the matter is already released");
        }
        HoldEvents.sync(c, m, approver);
        for (String task : RecordsStore.strings(c, "SELECT task_id FROM tasks WHERE kind = ? AND subject_id = ? AND state = 'OPEN'", RecordsVocabulary.TASK_HOLD_NOTICE, m)) {
            store.closeTask(c, UUID.fromString(task), approver, "DISMISSED", "The matter was released; nothing more need be kept for it.");
        }
        store.audit(c, approver, RecordsVocabulary.AUDIT_MATTER_RELEASE, m.toString(), "ALLOWED", null);
    }

    private static UUID matter(String payloadJson) {
        try {
            return UUID.fromString(Payload.need(Payload.read(payloadJson), "matter"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("there is no such matter");
        }
    }

    private static String code(Connection c, UUID m) throws SQLException {
        String code = RecordsStore.one(c, "SELECT code FROM legal_matters WHERE matter_id = ?", m);
        if (code == null) {
            throw new IllegalArgumentException("there is no such matter");
        }
        return code;
    }
}
