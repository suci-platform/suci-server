// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.Seats;
import com.ash.suci.records.store.Digest;
import com.ash.suci.records.store.Payload;
import com.ash.suci.records.store.RecordsStore;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code erasure.approve} (S17 §6, ruling 5): the second of the three people. Proposed with erasure.propose and approved with change.approve
 * over the installation (a compliance officer); the approver is never the proposer (three_people, checked here first for one plain sentence),
 * and the request records the change's own approver. A held Edition refuses the approval with the hold sentence (the change is recorded
 * FAILED and the request stays PROPOSED, to be approved again once the matter is released); the destroying transaction judges the hold again.
 * The summary names how many Editions and the basis, never a title or the subject. Stateless.
 */
public final class ErasureChanges implements ChangeHandler {

    /** The change's reason: a fixed sentence (S17 review B4p); the basis and the case say why, and a free sentence could name the subject. */
    public static final String REASON = "An approved erasure of named Editions; the request holds its basis.";

    private final RecordsStore store;

    public ErasureChanges(RecordsStore store) {
        this.store = store;
    }

    @Override
    public String kind() {
        return RecordsVocabulary.CHANGE_ERASURE_APPROVE;
    }

    @Override
    public String proposePermission() {
        return RecordsVocabulary.ERASURE_PROPOSE;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        request(payloadJson);
        return null;
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.empty();
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        UUID id = request(payloadJson);
        Row r = row(c, id, false);
        return new Description("Erase " + r.cards().size() + (r.cards().size() == 1 ? " Edition" : " Editions") + " (basis " + r.basis() + ", request " + id + ").",
                "{\"before\":{\"state\":\"" + r.state() + "\"},\"after\":{\"state\":\"APPROVED\"}}");
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        UUID id = request(payloadJson);
        Row r = row(c, id, false);
        return Digest.sha256(id + "|" + r.state() + "|" + r.proposedBy() + "|" + String.join(",", r.cards()));
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        UUID id = request(payloadJson);
        Row r = row(c, id, true);
        if (!"PROPOSED".equals(r.state())) {
            throw new IllegalStateException("REFUSED_HOLD".equals(r.state()) ? RecordsVocabulary.REFUSED_HOLD : "the erasure is no longer waiting for approval");
        }
        if (RecordsStore.samePerson(c, r.proposedBy(), approver)) {
            throw new IllegalStateException(Seats.THREE_PEOPLE);
        }
        if (RecordsStore.exists(c, "SELECT 1 FROM erasure_request_cards rc WHERE rc.request_id = ? AND card_held(rc.card_id)", id)) {
            throw new IllegalStateException(RecordsVocabulary.REFUSED_HOLD);
        }
        Applying a = ChangeHandler.applying(c);
        RecordsStore.exec(c, "UPDATE erasure_requests SET state = 'APPROVED', approved_by = ?, approved_at = now(), change_id = ? WHERE request_id = ?",
                approver, a.changeId(), id);
        store.audit(c, approver, RecordsVocabulary.AUDIT_ERASURE, id.toString(), "ALLOWED", "approve");
    }

    static UUID request(String payloadJson) {
        try {
            return UUID.fromString(Payload.need(Payload.read(payloadJson), "request"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("there is no such erasure");
        }
    }

    record Row(String state, String basis, String proposedBy, List<String> cards) {
    }

    static Row row(Connection c, UUID id, boolean lock) throws SQLException {
        List<String[]> rows = RecordsStore.rows(c, "SELECT state, basis, proposed_by FROM erasure_requests WHERE request_id = ?" + (lock ? " FOR UPDATE" : ""),
                rs -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)}, id);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("there is no such erasure");
        }
        List<String> cards = RecordsStore.strings(c, "SELECT card_id::text FROM erasure_request_cards WHERE request_id = ? ORDER BY card_id", id);
        String[] r = rows.getFirst();
        return new Row(r[0], r[1], r[2], cards);
    }
}
