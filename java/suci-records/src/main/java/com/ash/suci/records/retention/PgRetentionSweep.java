// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.retention;

import static com.ash.suci.records.store.RecordsStore.exec;
import static com.ash.suci.records.store.RecordsStore.rows;

import com.ash.suci.records.RecordsSettings;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.store.RecordsStore;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The retention sweep in PostgreSQL (S17 §4): walks every published, unshredded Edition that a schedule rules, a batch a transaction, each
 * fenced by the {@code retention-sweep} lease's token (a stale token writes nothing and stops the pass). For an Edition due today or before
 * (the bank's time zone; a KEEP moves the day to its keep-until day) with no item open and none destroyed, it makes one disposition item,
 * DUE, or HELD when card_held, and a {@code disposition.review} task for the Volume's owner, or with no owner its curators. It also moves
 * open items between DUE and HELD as matters open and are released. <b>It destroys nothing</b>: a person decides, a second approves, a third
 * destroys ({@link com.ash.suci.records.disposition.Disposition}). Stateless.
 */
public final class PgRetentionSweep implements RetentionSweep {

    private static final Logger LOG = Logger.getLogger(PgRetentionSweep.class.getName());
    /** Editions read in one fenced transaction. */
    static final int BATCH = 500;
    /** Who the sweep's audit lines name. */
    public static final String ACTOR = "retention-sweep";

    private final RecordsStore store;
    private final RecordsSettings settings;

    public PgRetentionSweep(RecordsStore store, RecordsSettings settings) {
        this.store = store;
        this.settings = settings;
    }

    private record Candidate(UUID card, long cardNo, UUID volume, RetentionSchedule schedule, Schedules.Triggers triggers, String lastState, LocalDate lastKeep) {
    }

    @Override
    public int sweep(long fencingToken) {
        int made = 0;
        long after = 0;
        while (true) {
            Batch b;
            try (Connection c = store.dataSource().getConnection()) {
                c.setAutoCommit(false);
                try {
                    b = batch(c, fencingToken, after);
                    if (b == null) {
                        c.rollback();
                        return made;                          // fenced: another holder has the lease
                    }
                    c.commit();
                } catch (SQLException | RuntimeException e) {
                    c.rollback();
                    throw e;
                }
            } catch (SQLException e) {
                LOG.log(Level.WARNING, "the retention sweep failed", e);
                throw new IllegalStateException("The retention sweep failed and will run again.", e);
            }
            made += b.made();
            if (b.last() < 0) {
                return made;
            }
            after = b.last();
        }
    }

    private record Batch(int made, long last) {
    }

    /** One fenced batch after card number {@code after}; null when the token no longer holds the lease. */
    private Batch batch(Connection c, long token, long after) throws SQLException {
        if (!RecordsStore.exists(c, "SELECT 1 FROM cluster_leases WHERE lease_name = ? AND fencing_token = ? AND expires_at > now() FOR SHARE",
                RecordsVocabulary.LEASE_RETENTION_SWEEP, token)) {
            return null;
        }
        if (after == 0) {
            rehold(c);                                        // open items follow the matters, once a pass, in its first fenced batch
        }
        LocalDate today = DueDates.day(RecordsStore.now(c), settings.zone());
        List<Candidate> cands = rows(c, "SELECT c.card_id, c.card_no, c.volume_node_id, " + Schedules.COLUMNS + ", " + Schedules.TRIGGERS
                + ", li.state, li.keep_until FROM catalog_cards c JOIN library_nodes v ON v.node_id = c.volume_node_id " + Schedules.RULING
                + " LEFT JOIN LATERAL (SELECT d.state, d.keep_until FROM disposition_items d WHERE d.card_id = c.card_id ORDER BY d.created_at DESC, d.item_id LIMIT 1) li ON TRUE "
                + "WHERE c.card_no > ? AND EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = c.card_id AND e.kind IN ('PUBLISHED','RELEASED')) "
                + "AND NOT EXISTS (SELECT 1 FROM edition_events x WHERE x.card_id = c.card_id AND x.kind = 'SHREDDED') "
                + "AND c.key_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM edition_keys k WHERE k.key_id = c.key_id AND k.state = 'DESTROYED') "
                + "ORDER BY c.card_no LIMIT " + BATCH,
                rs -> new Candidate(rs.getObject(1, UUID.class), rs.getLong(2), rs.getObject(3, UUID.class), Schedules.schedule(rs, 4), Schedules.Triggers.read(rs, 13),
                        rs.getString(16), RecordsStore.date(rs, 17)), after);
        int made = 0;
        for (Candidate k : cands) {
            Optional<LocalDate> due = due(k);
            if (due.isEmpty() || !DueDates.isDue(due.get(), today)) {
                continue;
            }
            List<UUID> item = rows(c, "INSERT INTO disposition_items (card_id, schedule_id, schedule_version, due_on, state) VALUES (?, ?, ?, ?, "
                    + "CASE WHEN EXISTS (SELECT 1 FROM card_holds(?)) THEN 'HELD' ELSE 'DUE' END) ON CONFLICT DO NOTHING RETURNING item_id", rs -> rs.getObject(1, UUID.class),
                    k.card(), k.schedule().id(), k.schedule().version(), due.get(), k.card());
            if (item.isEmpty()) {
                continue;                                     // another pass made it first
            }
            review(c, item.getFirst(), k.card(), k.volume());
            store.audit(c, ACTOR, RecordsVocabulary.AUDIT_DISPOSITION, item.getFirst().toString(), "ALLOWED", "due");
            made++;
        }
        return new Batch(made, cands.size() < BATCH ? -1 : cands.getLast().cardNo());
    }

    /**
     * The day an Edition is due, or empty: never while an item is open (DUE, HELD, APPROVED, FAILED) or after one was destroyed; after a KEEP,
     * its keep-until day; otherwise the schedule's.
     */
    private Optional<LocalDate> due(Candidate k) {
        if (k.lastState() != null) {
            return "KEPT".equals(k.lastState()) ? Optional.ofNullable(k.lastKeep()) : Optional.empty();
        }
        return DueDates.due(k.schedule().trigger(), k.schedule().period(), settings.zone(), k.triggers().published(), k.triggers().superseded(),
                k.triggers().event());
    }

    /** The review task: the Volume's owner (a person or a group), or with no owner, whoever curates there. */
    static void review(Connection c, UUID item, UUID card, UUID volume) throws SQLException {
        exec(c, "INSERT INTO tasks (kind, node_id, card_id, subject_id, assignee_principal, assignee_group, by_permission) "
                + "SELECT ?, ?, ?, ?, o.principal_id, o.group_id, NULL FROM volume_owners o WHERE o.node_id = ? AND o.tx_to IS NULL "
                + "AND o.valid_from <= now() AND (o.valid_to IS NULL OR o.valid_to > now()) "
                + "UNION ALL SELECT ?, ?, ?, ?, NULL, NULL, 'content.curate' WHERE NOT EXISTS (SELECT 1 FROM volume_owners o WHERE o.node_id = ? AND o.tx_to IS NULL "
                + "AND o.valid_from <= now() AND (o.valid_to IS NULL OR o.valid_to > now())) ON CONFLICT DO NOTHING",
                RecordsVocabulary.TASK_DISPOSITION_REVIEW, volume, card, item, volume, RecordsVocabulary.TASK_DISPOSITION_REVIEW, volume, card, item, volume);
    }

    /**
     * Open items follow the matters: DUE, APPROVED or FAILED becomes HELD while card_held; HELD becomes DUE when nothing holds it, then
     * APPROVED again if it was approved to be destroyed (the approval is written once and kept).
     */
    static void rehold(Connection c) throws SQLException {
        // a label, not a judgement (L3r): card_holds without the hold lock, so a matter being opened never waits for the sweep; every open
        // item, whether or not a schedule still rules its Edition; the destruction judges the hold again, under the lock (card_held)
        exec(c, "UPDATE disposition_items d SET state = 'HELD' WHERE d.state IN ('DUE','APPROVED','FAILED') AND EXISTS (SELECT 1 FROM card_holds(d.card_id))");
        exec(c, "UPDATE disposition_items d SET state = 'DUE' WHERE d.state = 'HELD' AND NOT EXISTS (SELECT 1 FROM card_holds(d.card_id))");
        // ruling 7: a hold pauses an approval and never undoes it
        exec(c, "UPDATE disposition_items SET state = 'APPROVED' WHERE state = 'DUE' AND approved_by IS NOT NULL AND decision = 'DESTROY' AND destroyed_by IS NULL");
    }
}
