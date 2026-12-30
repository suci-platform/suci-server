// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.disposition;

import static com.ash.suci.records.store.RecordsStore.exec;
import static com.ash.suci.records.store.RecordsStore.exists;
import static com.ash.suci.records.store.RecordsStore.holds;
import static com.ash.suci.records.store.RecordsStore.rows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import com.ash.suci.records.RecordsSettings;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.Sealed;
import com.ash.suci.records.Seats;
import com.ash.suci.records.certificates.Certificate;
import com.ash.suci.records.certificates.CertificateBody;
import com.ash.suci.records.certificates.Certificates;
import com.ash.suci.records.holds.PgHolds;
import com.ash.suci.records.retention.DueDates;
import com.ash.suci.records.store.Payload;
import com.ash.suci.records.store.RecordsStore;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Disposition in PostgreSQL (S17 §4, §5; ruling 5): never automatic, three different people, the hold judged last.
 *
 * <ol>
 * <li>{@link #decide}: a holder of disposition.decide at the Volume proposes DESTROY, or KEEP until a later day, with one sealed sentence.</li>
 * <li>{@link #proposeApproval}: the {@code disposition.approve} change; a second person approves it ({@link DispositionChanges}).</li>
 * <li>{@link #destroy}: a holder of keys.manage who is neither carries out an approved DESTROY with the existing key.shred. In one transaction:
 * the key's row is locked, the hold judged (card_held), the key destroyed and every derived copy cleared, the certificate issued and the item
 * marked DESTROYED. A hold refuses it and the item becomes HELD; any other failure leaves the item FAILED and the key whole (the transaction
 * rolled back), and it is tried again until it ends.</li>
 * </ol>
 * The newest Edition of a live Volume (an older Edition still readable) is never destroyed here: readers would fall back to the older one by
 * the publication rule, and this release cannot withdraw a Volume in the same change ({@link #NEWEST}). Anyone without the right hears the
 * 404 of a missing item ({@link #NO_ITEM}). Keeps only final configuration.
 */
public final class PgDisposition implements Disposition {

    public static final String NO_ITEM = "There is no such item.";
    public static final String NEWEST = "A Volume is destroyed oldest first: its newest Edition goes after every older one.";
    public static final String DECIDER_FILES = "Only the person who decided an item files its approval.";
    /** Who reads items: each over the Volumes their role covers (L5r). */
    private static final String[] READERS = {RecordsVocabulary.RETENTION_MANAGE, RecordsVocabulary.AUDIT_READ, RecordsVocabulary.KEYS_MANAGE,
            RecordsVocabulary.DISPOSITION_DECIDE};
    public static final String NO_KEY = "This Edition has no key, so it cannot be destroyed by key.shred.";
    public static final String NOT_APPROVED = "Only an item approved for destruction is destroyed.";
    public static final String FAILED_WHOLE = "The destruction failed and left the key whole; try again.";

    private final RecordsStore store;
    private final PgAdminChanges changes;
    private final PgEditionKeys keys;
    private final Certificates certificates;
    private final RecordsSettings settings;
    private final PgHolds holdsReader = new PgHolds();

    public PgDisposition(RecordsStore store, PgAdminChanges changes, PgEditionKeys keys, Certificates certificates, RecordsSettings settings) {
        this.store = store;
        this.changes = changes;
        this.keys = keys;
        this.certificates = certificates;
        this.settings = settings;
    }

    /** The AAD an item's note is sealed under. */
    static String noteAad(UUID item) {
        return "suci-disposition/note/" + item;
    }

    @Override
    public void decide(UUID item, Decision decision, LocalDate keepUntil, String sentence, String actor) {
        store.act(RecordsVocabulary.AUDIT_DISPOSITION, String.valueOf(item), actor, c -> {
            Item it = item(c, item, true);
            if (it == null || !holds(c, actor, RecordsVocabulary.DISPOSITION_DECIDE, it.path())) {
                throw new RecordsException(Kind.MISSING, NO_ITEM);
            }
            // the right first, then the value (B2)
            if (decision == null) {
                throw new RecordsException(Kind.INVALID, "A decision is DESTROY or KEEP.");
            }
            String note = RecordsStore.sentence(sentence, "A decision's reason");
            if (it.decidedBy() != null || !("DUE".equals(it.state()) || "HELD".equals(it.state()))) {
                throw new RecordsException(Kind.REFUSED, "This item is already decided.");
            }
            LocalDate today = DueDates.day(RecordsStore.now(c), settings.zone());
            if (decision == Decision.KEEP && (keepUntil == null || !keepUntil.isAfter(today))) {
                throw new RecordsException(Kind.INVALID, "A KEEP takes a later day for the next review.");
            }
            if (decision == Decision.DESTROY && keepUntil != null) {
                throw new RecordsException(Kind.INVALID, "Only a KEEP takes a day for the next review.");
            }
            Sealed s = store.seal(c, noteAad(item), note);
            exec(c, "UPDATE disposition_items SET decision = ?, keep_until = ?, decided_by = ?, decided_at = now(), note_enc = ?, key_enc = ? WHERE item_id = ?",
                    decision.name(), keepUntil, actor, s.enc(), s.keyEnc(), item);
            for (String task : RecordsStore.strings(c, "SELECT task_id FROM tasks WHERE kind = ? AND subject_id = ? AND state = 'OPEN'",
                    RecordsVocabulary.TASK_DISPOSITION_REVIEW, item)) {
                store.closeTask(c, UUID.fromString(task), actor, "DONE", note);
            }
            store.audit(c, actor, RecordsVocabulary.AUDIT_DISPOSITION, item.toString(), "ALLOWED", "decide." + decision.name());
            return null;
        });
    }

    @Override
    public UUID proposeApproval(UUID item, String reason, String actor) {
        return store.act("change.propose", String.valueOf(item), actor, c -> {
            Item it = item(c, item, false);
            if (it == null || !holds(c, actor, RecordsVocabulary.DISPOSITION_DECIDE, it.path())) {
                throw new RecordsException(Kind.MISSING, NO_ITEM);
            }
            String why = RecordsStore.sentence(reason, "An approval's reason");
            if (it.decidedBy() == null) {
                throw new RecordsException(Kind.REFUSED, "This item has not been decided.");
            }
            if (!RecordsStore.samePerson(c, it.decidedBy(), actor)) {
                // L2r: whoever files it is the decider, so the destroyer is never a fourth person who also filed it
                throw new RecordsException(Kind.REFUSED, DECIDER_FILES);
            }
            if (!"DUE".equals(it.state())) {
                throw new RecordsException(Kind.REFUSED, "HELD".equals(it.state()) ? RecordsVocabulary.REFUSED_HOLD : "This item is no longer waiting for approval.");
            }
            if ("DESTROY".equals(it.decision()) && newestOfLive(c, it.card())) {
                throw new RecordsException(Kind.REFUSED, NEWEST);
            }
            if (exists(c, "SELECT 1 FROM admin_changes WHERE kind = ? AND state = 'PROPOSED' AND payload ->> 'item' = ?", RecordsVocabulary.CHANGE_DISPOSITION_APPROVE,
                    item.toString())) {
                throw new RecordsException(Kind.REFUSED, "An approval of this item is already waiting for a second person.");
            }
            try {
                return changes.propose(c, RecordsVocabulary.CHANGE_DISPOSITION_APPROVE, Payload.of("item", item.toString(), "volume", it.volume().toString()), why, actor);
            } catch (PgAdminChanges.Refusal e) {
                throw new RecordsException(e.status() == 404 ? Kind.MISSING : e.status() == 400 ? Kind.INVALID : Kind.REFUSED, sentence(e.getMessage()));
            }
        });
    }

    @Override
    public UUID destroy(UUID item, String actor) {
        Item it;
        try {
            it = store.read(c -> {
                Item x = item(c, item, false);
                if (x == null || !holds(c, actor, RecordsVocabulary.KEYS_MANAGE, x.path())) {
                    throw new RecordsException(Kind.MISSING, NO_ITEM);
                }
                if (!("APPROVED".equals(x.state()) || "FAILED".equals(x.state())) || !"DESTROY".equals(x.decision())) {
                    throw new RecordsException(Kind.REFUSED, "HELD".equals(x.state()) ? holdsReader.refusal(c, x.card(), actor) : NOT_APPROVED);
                }
                new Seats(x.decidedBy(), x.approvedBy(), actor).check((a, b) -> samePerson(c, a, b));
                if (x.keyId() == null) {
                    throw new RecordsException(Kind.REFUSED, NO_KEY);
                }
                if (newestOfLive(c, x.card())) {
                    throw new RecordsException(Kind.REFUSED, NEWEST);
                }
                return x;
            });
        } catch (RecordsException e) {
            store.alone(actor, RecordsVocabulary.AUDIT_DISPOSITION, String.valueOf(item), e.kind() == Kind.FAILED ? "FAILED" : "DENIED");
            throw e;
        }
        UUID certificate = UUID.randomUUID();
        try {
            keys.destroy(it.keyId(), actor, it.changeId(), (c, shred) -> {
                if (!exists(c, "SELECT 1 FROM disposition_items WHERE item_id = ? AND state IN ('APPROVED','FAILED') FOR UPDATE", item)) {
                    throw new SQLException("suci: the item is no longer approved for destruction", "55000");
                }
                // L1r: oldest first, judged again here, under the key's lock (the Edition is already counted SHREDDED, so only older ones count)
                if (newestOfLive(c, it.card())) {
                    throw new SQLException("suci: " + NEWEST, "55000");
                }
                java.time.Instant at = RecordsStore.now(c);
                certificates.issue(c, new Certificate(certificate, it.card(), it.callNumber(), it.edition(), shred.keyId(), shred.wipedAt(), "SCHEDULE",
                        CertificateBody.schedule(it.scheduleCode(), it.scheduleVersion(), it.citation()), it.decidedBy(), it.approvedBy(), actor, shred.removed(), at));
                exec(c, "UPDATE disposition_items SET state = 'DESTROYED', destroyed_by = ?, destroyed_at = now(), certificate_id = ?, failure = NULL WHERE item_id = ?",
                        actor, certificate, item);
                store.audit(c, actor, RecordsVocabulary.AUDIT_DISPOSITION, item.toString(), "ALLOWED", "destroy");
                store.audit(c, actor, RecordsVocabulary.AUDIT_CERTIFICATE, certificate.toString(), "ALLOWED", null);
            });
            return certificate;
        } catch (KeyException e) {
            if (PgEditionKeys.LEGAL_HOLD.equals(e.getMessage())) {
                String sentence = afterward(item, actor, "HELD", null, "DENIED", c -> holdsReader.refusal(c, it.card(), actor));
                throw new RecordsException(Kind.REFUSED, sentence == null ? RecordsVocabulary.REFUSED_HOLD : sentence, e);
            }
            if (PgEditionKeys.THREE_PEOPLE.equals(e.getMessage())) {
                afterward(item, actor, null, null, "DENIED", c -> null);
                throw new RecordsException(Kind.REFUSED, Seats.THREE_PEOPLE, e);
            }
            if (String.valueOf(e.getMessage()).contains("already destroyed")) {
                afterward(item, actor, "FAILED", "key.gone", "FAILED", c -> null);
                throw new RecordsException(Kind.REFUSED, "The Edition's key was already destroyed by another change.", e);
            }
            String refused = RecordsStore.refusal(e);
            boolean rule = !refused.equals("The records store failed.");
            afterward(item, actor, "FAILED", rule ? "refused" : "shred.failed", rule ? "DENIED" : "FAILED", c -> null);
            throw new RecordsException(rule ? Kind.REFUSED : Kind.FAILED, rule ? refused : busyOr(e), e);
        } catch (RuntimeException e) {
            afterward(item, actor, "FAILED", "shred.failed", "FAILED", c -> null);
            throw new RecordsException(Kind.FAILED, FAILED_WHOLE, e);
        }
    }

    @Override
    public List<DispositionItem> items(DispositionState state, String actor) {
        return store.read(c -> {
            List<String> scopes = RecordsStore.scopes(c, actor, READERS);
            if (scopes.isEmpty()) {
                return List.<DispositionItem>of();
            }
            return rows(c, "SELECT d.item_id, d.card_id, d.schedule_id, d.schedule_version, d.due_on, d.state, d.decision, d.keep_until, d.decided_by, "
                    + "d.approved_by, d.destroyed_by, d.certificate_id FROM disposition_items d JOIN catalog_cards cc ON cc.card_id = d.card_id "
                    + "JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE n.ltree_path <@ ANY (?::ltree[]) AND (?::text IS NULL OR d.state = ?::text) "
                    + "ORDER BY d.due_on, d.created_at, d.item_id", PgDisposition::row, c.createArrayOf("text", scopes.toArray()),
                    state == null ? null : state.name(), state == null ? null : state.name());
        });
    }

    /** Whether {@code actor} may read items (retention.manage, audit.read, keys.manage or disposition.decide). */
    public boolean mayRead(String actor) {
        return store.read(c -> !RecordsStore.scopes(c, actor, READERS).isEmpty());
    }

    /** One item for whoever may read items (retention.manage, audit.read, keys.manage or disposition.decide); anyone else hears {@link #NO_ITEM}. */
    public DispositionItem item(UUID item, String actor) {
        return store.read(c -> {
            List<String> scopes = RecordsStore.scopes(c, actor, READERS);
            List<DispositionItem> out = scopes.isEmpty() ? List.of() : rows(c, "SELECT d.item_id, d.card_id, d.schedule_id, d.schedule_version, d.due_on, "
                    + "d.state, d.decision, d.keep_until, d.decided_by, d.approved_by, d.destroyed_by, d.certificate_id FROM disposition_items d "
                    + "JOIN catalog_cards cc ON cc.card_id = d.card_id JOIN library_nodes n ON n.node_id = cc.volume_node_id "
                    + "WHERE d.item_id = ? AND n.ltree_path <@ ANY (?::ltree[])", PgDisposition::row, item, c.createArrayOf("text", scopes.toArray()));
            if (out.isEmpty()) {
                throw new RecordsException(Kind.MISSING, NO_ITEM);
            }
            return out.getFirst();
        });
    }

    // ------------------------------------------------------------------------------------------------------------------------ helpers

    private static DispositionItem row(java.sql.ResultSet rs) throws SQLException {
        String decision = rs.getString(7);
        return new DispositionItem(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getInt(4), RecordsStore.date(rs, 5),
                DispositionState.valueOf(rs.getString(6)), decision == null ? null : Decision.valueOf(decision), RecordsStore.date(rs, 8),
                new Seats(rs.getString(9), rs.getString(10), rs.getString(11)), rs.getObject(12, UUID.class));
    }

    /** What the destroying side needs to know of an item. */
    private record Item(UUID card, String state, String decision, String decidedBy, String approvedBy, UUID changeId, String keyId, CallNumber callNumber,
            CallNumber volume, String path, int edition, String scheduleCode, int scheduleVersion, String citation) {
    }

    private static Item item(Connection c, UUID item, boolean lock) throws SQLException {
        if (item == null) {
            return null;
        }
        List<Item> out = rows(c, "SELECT d.card_id, d.state, d.decision, d.decided_by, d.approved_by, d.change_id, cc.key_id, n.call_number, n.ltree_path::text, "
                + "cc.version_num, s.code, s.version, s.citation FROM disposition_items d JOIN catalog_cards cc ON cc.card_id = d.card_id "
                + "JOIN library_nodes n ON n.node_id = cc.volume_node_id JOIN retention_schedules s ON s.schedule_id = d.schedule_id AND s.version = d.schedule_version "
                + "WHERE d.item_id = ?" + (lock ? " FOR UPDATE OF d" : ""), rs -> {
                    CallNumber volume = CallNumber.parse(rs.getString(8));
                    return new Item(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getObject(6, UUID.class),
                            rs.getString(7), volume, volume, rs.getString(9), rs.getInt(10), rs.getString(11), rs.getInt(12), rs.getString(13));
                }, item);
        return out.isEmpty() ? null : out.getFirst();
    }

    /** An Edition that was published and is not shredded: it counts in the oldest-first rule, readable now or expired. */
    private static final String LIVE = "EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = %1$s.card_id AND e.kind IN ('PUBLISHED','RELEASED')) "
            + "AND NOT EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = %1$s.card_id AND e.kind = 'SHREDDED')";

    /**
     * Ruling 1 (§4, oldest first): whether the card is the newest published Edition of its Volume while an older published one is not yet
     * shredded. Destroying it would bring the older one back to readers, so a Volume goes oldest first and its newest last. Never asks about
     * the card's own shred, so it holds the same inside the destroying transaction, after the SHREDDED event (L1r).
     */
    static boolean newestOfLive(Connection c, UUID card) throws SQLException {
        return exists(c, "SELECT 1 FROM catalog_cards cc WHERE cc.card_id = ? "
                + "AND NOT EXISTS (SELECT 1 FROM catalog_cards n WHERE n.volume_node_id = cc.volume_node_id AND n.version_num > cc.version_num AND "
                + LIVE.formatted("n") + ") "
                + "AND EXISTS (SELECT 1 FROM catalog_cards o WHERE o.volume_node_id = cc.volume_node_id AND o.version_num < cc.version_num AND "
                + LIVE.formatted("o") + ")", card);
    }

    private static boolean samePerson(Connection c, String a, String b) {
        try {
            return RecordsStore.samePerson(c, a, b);
        } catch (SQLException e) {
            throw new RecordsException(Kind.FAILED, "The records store could not be read.", e);
        }
    }

    /**
     * After a destruction that did not happen: the item moves to {@code state} (HELD under a hold, FAILED with a code otherwise; null leaves it
     * as it is), an audit line, and the sentence the caller hears (worked out in the same transaction).
     */
    private String afterward(UUID item, String actor, String state, String failure, String outcome, RecordsStore.Work<String> sentence) {
        try (Connection c = store.dataSource().getConnection()) {
            c.setAutoCommit(false);
            try {
                if (state != null) {
                    exec(c, "UPDATE disposition_items SET state = ?, failure = CASE WHEN ? = 'FAILED' THEN ? ELSE failure END WHERE item_id = ? "
                            + "AND state IN ('APPROVED','FAILED') AND state <> ?", state, state, failure, item, state);
                }
                String s = sentence.run(c);
                store.audit(c, actor, RecordsVocabulary.AUDIT_DISPOSITION, item.toString(), outcome, failure);
                c.commit();
                return s;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                store.alone(actor, RecordsVocabulary.AUDIT_DISPOSITION, item.toString(), outcome);
                return null;
            }
        } catch (SQLException e) {
            return null;
        }
    }

    private static String busyOr(KeyException e) {
        String m = String.valueOf(e.getMessage());
        return m.contains("graph store") || m.contains("interrupted") ? m : FAILED_WHOLE;
    }

    static String sentence(String m) {
        String s = m == null || m.isBlank() ? "The change could not be proposed" : m.strip();
        s = Character.toUpperCase(s.charAt(0)) + s.substring(1);
        return s.endsWith(".") ? s : s + ".";
    }
}
