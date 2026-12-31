// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.retention;

import com.ash.suci.records.store.RecordsStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * The one query that says which schedule rules an Edition and what its trigger days are (S17 §4): the schedule of its record class if the
 * ontology gives it one (the submitter's metadata, {@code collected_meta.recordClass}, never what a model read out of the text; ruling 2), else the nearest binding up the tree, else none (and an Edition
 * with none is never due). Current versions only, valid now. Shared by {@link PgRetention} and {@link PgRetentionSweep}.
 */
final class Schedules {

    private Schedules() {
    }

    /** The columns of a schedule, in this order, in {@link #RULING}. */
    static final String COLUMNS = "s.schedule_id, s.version, s.code, s.record_class_iri, s.period, s.trigger, s.event_concept, s.action, s.citation";

    /** The ruling schedule of card {@code c} (an alias over catalog_cards, with its Volume as {@code v}), as a lateral subquery {@code s}. */
    static final String RULING = "CROSS JOIN LATERAL (SELECT x.schedule_id, x.version, x.code, x.record_class_iri, x.period, x.trigger, x.event_concept, x.action, "
            + "x.citation FROM (SELECT rs.schedule_id, rs.version, rs.code, rs.record_class_iri, rs.period, rs.trigger, rs.event_concept, rs.action, rs.citation, "
            + "0 AS rank, 0 AS depth FROM retention_schedules rs WHERE rs.tx_to IS NULL AND rs.valid_from <= now() AND (rs.valid_to IS NULL OR rs.valid_to > now()) "
            + "AND rs.record_class_iri IS NOT NULL AND rs.record_class_iri = c.collected_meta ->> 'recordClass' "
            + "UNION ALL SELECT rs.schedule_id, rs.version, rs.code, rs.record_class_iri, rs.period, rs.trigger, rs.event_concept, rs.action, rs.citation, "
            + "1, nlevel(n.ltree_path) FROM retention_bindings b JOIN library_nodes n ON n.node_id = b.node_id AND n.ltree_path @> v.ltree_path "
            + "JOIN retention_schedules rs ON rs.schedule_id = b.schedule_id AND rs.tx_to IS NULL AND rs.valid_from <= now() AND (rs.valid_to IS NULL OR rs.valid_to > now()) "
            + "WHERE b.tx_to IS NULL AND b.valid_from <= now() AND (b.valid_to IS NULL OR b.valid_to > now())) x ORDER BY x.rank, x.depth DESC LIMIT 1) s";

    /** The trigger instants and day of card {@code c} under schedule {@code s}: published_at, superseded_at, event_on. */
    static final String TRIGGERS = "(SELECT min(e.at) FROM edition_events e WHERE e.card_id = c.card_id AND e.kind IN ('PUBLISHED','RELEASED')), "
            + "(SELECT min(e.at) FROM catalog_cards n2 JOIN edition_events e ON e.card_id = n2.card_id AND e.kind IN ('PUBLISHED','RELEASED') "
            + "WHERE n2.volume_node_id = c.volume_node_id AND n2.version_num > c.version_num), "
            + "(SELECT max(r.occurred_on) FROM retention_events r WHERE r.volume_node_id = c.volume_node_id AND r.event_concept = s.event_concept)";

    /** A schedule read from {@link #COLUMNS} starting at column {@code at}. */
    static RetentionSchedule schedule(ResultSet rs, int at) throws SQLException {
        return new RetentionSchedule(rs.getObject(at, UUID.class), rs.getInt(at + 1), rs.getString(at + 2), rs.getString(at + 3),
                DueDates.period(rs.getString(at + 4)), RetentionTrigger.valueOf(rs.getString(at + 5)), rs.getString(at + 6),
                RetentionAction.valueOf(rs.getString(at + 7)), rs.getString(at + 8));
    }

    /** The trigger instants read from {@link #TRIGGERS} starting at column {@code at}. */
    record Triggers(Instant published, Instant superseded, LocalDate event) {
        static Triggers read(ResultSet rs, int at) throws SQLException {
            return new Triggers(RecordsStore.instant(rs, at), RecordsStore.instant(rs, at + 1), RecordsStore.date(rs, at + 2));
        }
    }
}
