// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.disposition;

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
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code disposition.approve} (S17 §4): the second of the three people. Proposed with disposition.decide and approved with retention.manage at
 * the Volume; the approver is never the person who decided (three_people, checked here first for one plain sentence), and the item records the
 * change's own approver (disposition_items_check: the approver is the person who approved the change, already APPROVED by the change store
 * before this runs). A DESTROY becomes APPROVED and waits for a key custodian who is neither; a KEEP becomes KEPT, and the sweep makes a new
 * item on its keep-until day. Stateless.
 */
public final class DispositionChanges implements ChangeHandler {

    /** The change's reason, fixed (leakage v11 ruling 4): a typed reason is kept in the clear, so an approval takes none; the item holds its sealed decision. */
    public static final String REASON = "An approved disposition of one Edition; the item holds its decision, sealed.";

    private final RecordsStore store;

    public DispositionChanges(RecordsStore store) {
        this.store = store;
    }

    @Override
    public String kind() {
        return RecordsVocabulary.CHANGE_DISPOSITION_APPROVE;
    }

    @Override
    public String proposePermission() {
        return RecordsVocabulary.DISPOSITION_DECIDE;
    }

    @Override
    public String approvePermission() {
        return RecordsVocabulary.RETENTION_MANAGE;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        Map<String, String> p = Payload.read(payloadJson);
        item(p);
        try {
            return CallNumber.parse(Payload.need(p, "volume"));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("there is no such item");
        }
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.empty();
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        UUID item = item(Payload.read(payloadJson));
        Row r = row(c, item, false);
        return new Description((r.decision().equals("DESTROY") ? "Destroy Edition " : "Keep Edition ") + r.edition() + " of " + r.volume()
                + (r.decision().equals("KEEP") ? " until " + r.keepUntil() : "") + ".", "{\"before\":{\"state\":\"" + r.state() + "\"},\"after\":{\"state\":\""
                + (r.decision().equals("DESTROY") ? "APPROVED" : "KEPT") + "\"}}");
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        UUID item = item(Payload.read(payloadJson));
        Row r = row(c, item, false);
        return Digest.sha256(item + "|" + r.state() + "|" + r.decision() + "|" + r.keepUntil() + "|" + r.decidedBy());
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        Map<String, String> p = Payload.read(payloadJson);
        UUID item = item(p);
        Row r = row(c, item, true);
        if (!r.volume().toString().equals(Payload.need(p, "volume"))) {
            throw new IllegalArgumentException("there is no such item");
        }
        if ("HELD".equals(r.state())) {
            throw new IllegalStateException(RecordsVocabulary.REFUSED_HOLD);
        }
        if (!"DUE".equals(r.state())) {
            throw new IllegalStateException("the item is no longer waiting for approval");
        }
        if (RecordsStore.samePerson(c, r.decidedBy(), approver)) {
            throw new IllegalStateException(Seats.THREE_PEOPLE);
        }
        Applying a = ChangeHandler.applying(c);
        String to = "DESTROY".equals(r.decision()) ? "APPROVED" : "KEPT";
        RecordsStore.exec(c, "UPDATE disposition_items SET state = ?, approved_by = ?, approved_at = now(), change_id = ? WHERE item_id = ?", to, approver, a.changeId(), item);
        store.audit(c, approver, RecordsVocabulary.AUDIT_DISPOSITION, item.toString(), "ALLOWED", "approve." + r.decision());
    }

    static UUID item(Map<String, String> p) {
        try {
            return UUID.fromString(Payload.need(p, "item"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("there is no such item");
        }
    }

    record Row(String state, String decision, java.time.LocalDate keepUntil, String decidedBy, CallNumber volume, int edition) {
    }

    static Row row(Connection c, UUID item, boolean lock) throws SQLException {
        List<Row> rows = RecordsStore.rows(c, "SELECT d.state, d.decision, d.keep_until, d.decided_by, n.call_number, cc.version_num FROM disposition_items d "
                + "JOIN catalog_cards cc ON cc.card_id = d.card_id JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE d.item_id = ?" + (lock ? " FOR UPDATE OF d" : ""),
                rs -> new Row(rs.getString(1), rs.getString(2), RecordsStore.date(rs, 3), rs.getString(4), CallNumber.parse(rs.getString(5)), rs.getInt(6)), item);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("there is no such item");
        }
        Row r = rows.getFirst();
        if (r.decision() == null) {
            throw new IllegalStateException("the item has not been decided");
        }
        return r;
    }
}
