// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.retention;

import static com.ash.suci.records.store.RecordsStore.exec;
import static com.ash.suci.records.store.RecordsStore.exists;
import static com.ash.suci.records.store.RecordsStore.holds;
import static com.ash.suci.records.store.RecordsStore.holdsAny;
import static com.ash.suci.records.store.RecordsStore.rows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import com.ash.suci.records.RecordsSettings;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.store.Payload;
import com.ash.suci.records.store.RecordsStore;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Retention schedules, bindings and events in PostgreSQL (S17 §4). Proposing a schedule or a binding needs retention.manage (over the whole
 * installation for a schedule, over the node for a binding) and waits for a second person ({@code retention.schedule.set},
 * {@code retention.bind}, applied by {@link RetentionChanges}). Recording an event needs retention.manage over the Volume and applies at once:
 * it hides nothing. Reading schedules allows audit.read too; anyone else hears the 404 of a missing schedule or node. Stateless.
 */
public final class PgRetention implements Retention {

    public static final String NO_SCHEDULE = "There is no such schedule.";
    public static final String NO_NODE = "There is no such node.";
    static final Pattern CODE = Pattern.compile("^[A-Z0-9][A-Z0-9._-]{0,39}$");
    static final Pattern IRI = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:[^\\s<>\"]+$");

    private final RecordsStore store;
    private final PgAdminChanges changes;
    private final RecordsSettings settings;

    public PgRetention(RecordsStore store, PgAdminChanges changes, RecordsSettings settings) {
        this.store = store;
        this.changes = changes;
        this.settings = settings;
    }

    @Override
    public UUID proposeSchedule(RetentionSchedule schedule, String reason, String actor) {
        if (schedule == null) {
            throw new RecordsException(Kind.INVALID, "A schedule needs a code, a period, a trigger, an action and a citation.");
        }
        return store.act("change.propose", String.valueOf(schedule.code()), actor, c -> {
            if (!holds(c, actor, RecordsVocabulary.RETENTION_MANAGE, "")) {
                throw new RecordsException(Kind.MISSING, NO_SCHEDULE);
            }
            // the right first, then the value (B2): a caller without it hears the 404 whatever they sent
            String payload = payload(schedule);
            String why = RecordsStore.sentence(reason, "A schedule's reason");
            if (schedule.id() != null && !exists(c, "SELECT 1 FROM retention_schedules WHERE schedule_id = ? AND tx_to IS NULL", schedule.id())) {
                throw new RecordsException(Kind.MISSING, NO_SCHEDULE);
            }
            return propose(c, RecordsVocabulary.CHANGE_RETENTION_SCHEDULE_SET, payload, why, actor);
        });
    }

    @Override
    public UUID proposeBinding(CallNumber node, UUID schedule, String reason, String actor) {
        return store.act("change.propose", String.valueOf(node), actor, c -> {
            RecordsStore.Node n = node == null ? null : RecordsStore.node(c, node);
            if (n == null || !holds(c, actor, RecordsVocabulary.RETENTION_MANAGE, n.path())) {
                throw new RecordsException(Kind.MISSING, NO_NODE);
            }
            String why = RecordsStore.sentence(reason, "A binding's reason");
            if (schedule == null || !exists(c, "SELECT 1 FROM retention_schedules WHERE schedule_id = ? AND tx_to IS NULL", schedule)) {
                throw new RecordsException(Kind.MISSING, NO_SCHEDULE);
            }
            return propose(c, RecordsVocabulary.CHANGE_RETENTION_BIND, Payload.of("node", node.toString(), "schedule", schedule.toString()), why, actor);
        });
    }

    @Override
    public UUID recordEvent(CallNumber volume, String eventConcept, LocalDate occurredOn, String actor) {
        String concept = eventConcept == null ? "" : eventConcept.strip();
        UUID line = UUID.randomUUID();
        return store.act(RecordsVocabulary.AUDIT_RETENTION_EVENT, line.toString(), actor, c -> {
            RecordsStore.Node n = volume == null ? null : RecordsStore.node(c, volume);
            if (n == null || !holds(c, actor, RecordsVocabulary.RETENTION_MANAGE, n.path())) {
                throw new RecordsException(Kind.MISSING, NO_NODE);
            }
            if (!IRI.matcher(concept).matches() || occurredOn == null) {
                throw new RecordsException(Kind.INVALID, "An event names its concept by IRI and the day it happened.");
            }
            if (!"VOLUME".equals(n.type())) {
                throw new RecordsException(Kind.INVALID, "An event happens to a Volume.");
            }
            LocalDate today = DueDates.day(RecordsStore.now(c), settings.zone());
            if (occurredOn.isAfter(today)) {
                throw new RecordsException(Kind.INVALID, "An event is recorded once it has happened.");
            }
            UUID id = UUID.fromString(RecordsStore.one(c, "INSERT INTO retention_events (volume_node_id, event_concept, occurred_on, recorded_by, change_id) "
                    + "VALUES (?, ?, ?, ?, ?) RETURNING event_id", n.id(), concept, occurredOn, actor, line));
            store.audit(c, actor, RecordsVocabulary.AUDIT_RETENTION_EVENT, line.toString(), "ALLOWED", null);
            return id;
        });
    }

    @Override
    public List<RetentionSchedule> schedules(String actor) {
        return store.read(c -> {
            if (!holdsAny(c, actor, RecordsVocabulary.RETENTION_MANAGE, RecordsVocabulary.AUDIT_READ)) {
                return List.<RetentionSchedule>of();
            }
            return rows(c, "SELECT " + Schedules.COLUMNS + " FROM retention_schedules s WHERE s.tx_to IS NULL ORDER BY s.code", rs -> Schedules.schedule(rs, 1));
        });
    }

    /** Whether {@code actor} may propose schedules (retention.manage over the installation): checked before any value is (B2). */
    public boolean manages(String actor) {
        return store.read(c -> holds(c, actor, RecordsVocabulary.RETENTION_MANAGE, ""));
    }

    /** Whether {@code actor} may read schedules and bindings (retention.manage or audit.read). */
    public boolean mayRead(String actor) {
        return store.read(c -> holdsAny(c, actor, RecordsVocabulary.RETENTION_MANAGE, RecordsVocabulary.AUDIT_READ));
    }

    /** The current bindings (node, schedule id) for retention.manage or audit.read; empty for anyone else. */
    public List<Binding> bindings(String actor) {
        return store.read(c -> {
            if (!holdsAny(c, actor, RecordsVocabulary.RETENTION_MANAGE, RecordsVocabulary.AUDIT_READ)) {
                return List.<Binding>of();
            }
            return rows(c, "SELECT n.call_number, b.schedule_id, b.set_by, b.tx_from FROM retention_bindings b JOIN library_nodes n ON n.node_id = b.node_id "
                    + "WHERE b.tx_to IS NULL ORDER BY n.ltree_path", rs -> new Binding(CallNumber.parse(rs.getString(1)), rs.getObject(2, UUID.class), rs.getString(3),
                    RecordsStore.instant(rs, 4)));
        });
    }

    /** A schedule bound to a node, from when (transaction time). */
    public record Binding(CallNumber node, UUID scheduleId, String setBy, java.time.Instant since) {
    }

    /** The events recorded for a Volume, for retention.manage over it or audit.read; anyone else hears the 404 of a missing node. */
    public List<RetentionEvent> events(CallNumber volume, String actor) {
        return store.read(c -> {
            RecordsStore.Node n = volume == null ? null : RecordsStore.node(c, volume);
            if (n == null || !(holds(c, actor, RecordsVocabulary.RETENTION_MANAGE, n.path()) || holds(c, actor, RecordsVocabulary.AUDIT_READ, ""))) {
                throw new RecordsException(Kind.MISSING, NO_NODE);
            }
            return rows(c, "SELECT event_id, event_concept, occurred_on, recorded_by FROM retention_events WHERE volume_node_id = ? ORDER BY occurred_on, recorded_at",
                    rs -> new RetentionEvent(rs.getObject(1, UUID.class), volume, rs.getString(2), RecordsStore.date(rs, 3), rs.getString(4)), n.id());
        });
    }

    @Override
    public Optional<RetentionSchedule> scheduleOf(UUID card) {
        return store.read(c -> {
            List<RetentionSchedule> s = rows(c, "SELECT " + Schedules.COLUMNS + " FROM catalog_cards c JOIN library_nodes v ON v.node_id = c.volume_node_id "
                    + Schedules.RULING + " WHERE c.card_id = ?", rs -> Schedules.schedule(rs, 1), card);
            return s.isEmpty() ? Optional.<RetentionSchedule>empty() : Optional.of(s.getFirst());
        });
    }

    @Override
    public Optional<LocalDate> dueOn(UUID card, RetentionSchedule schedule) {
        return store.read(c -> {
            List<Schedules.Triggers> t = rows(c, "SELECT " + Schedules.TRIGGERS + " FROM catalog_cards c CROSS JOIN (SELECT ?::text AS event_concept) s "
                    + "WHERE c.card_id = ?", rs -> Schedules.Triggers.read(rs, 1), schedule.eventConcept(), card);
            if (t.isEmpty()) {
                return Optional.<LocalDate>empty();
            }
            Schedules.Triggers x = t.getFirst();
            return DueDates.due(schedule.trigger(), schedule.period(), settings.zone(), x.published(), x.superseded(), x.event());
        });
    }

    // ------------------------------------------------------------------------------------------------------------------------ helpers

    private UUID propose(Connection c, String kind, String payload, String why, String actor) throws SQLException {
        try {
            return changes.propose(c, kind, payload, why, actor);
        } catch (PgAdminChanges.Refusal e) {
            throw new RecordsException(e.status() == 404 ? Kind.MISSING : e.status() == 400 ? Kind.INVALID : Kind.REFUSED, sentence(e.getMessage()));
        }
    }

    /** The payload of a retention.schedule.set: the schedule as it will be, checked here so a bad one is never proposed. */
    static String payload(RetentionSchedule s) {
        String code = s.code() == null ? "" : s.code().strip();
        if (!CODE.matcher(code).matches()) {
            throw new RecordsException(Kind.INVALID, "A schedule's code is 1 to 40 capital letters, digits, dots, dashes or underscores.");
        }
        if (s.period() == null || s.period().isNegative() || s.period().isZero()) {
            throw new RecordsException(Kind.INVALID, "A retention period is longer than nothing.");
        }
        if (s.trigger() == null || s.action() == null) {
            throw new RecordsException(Kind.INVALID, "A schedule names its trigger and its action.");
        }
        if ((s.trigger() == RetentionTrigger.EVENT) != (s.eventConcept() != null && !s.eventConcept().isBlank())) {
            throw new RecordsException(Kind.INVALID, "An EVENT schedule names its event's concept, and only an EVENT schedule does.");
        }
        if (s.eventConcept() != null && !IRI.matcher(s.eventConcept().strip()).matches()) {
            throw new RecordsException(Kind.INVALID, "An event's concept is an IRI.");
        }
        if (s.recordClassIri() != null && !IRI.matcher(s.recordClassIri().strip()).matches()) {
            throw new RecordsException(Kind.INVALID, "A record class is an IRI.");
        }
        String citation = s.citation() == null ? "" : s.citation().strip();
        if (citation.isEmpty() || citation.length() > 200 || citation.contains("\n")) {
            throw new RecordsException(Kind.INVALID, "A schedule cites the rule it rests on in at most 200 characters.");
        }
        if (com.ash.suci.records.certificates.CertificateBody.hashLike(citation)) {
            // the citation goes on every certificate of this schedule: refused now, not years later at the destruction (B1)
            throw new RecordsException(Kind.INVALID, "A citation holds nothing that could be a hash.");
        }
        return Payload.of("schedule", s.id() == null ? null : s.id().toString(), "code", code,
                "recordClass", s.recordClassIri() == null ? null : s.recordClassIri().strip(), "period", s.period().toString(), "trigger", s.trigger().name(),
                "eventConcept", s.eventConcept() == null || s.eventConcept().isBlank() ? null : s.eventConcept().strip(), "action", s.action().name(),
                "citation", citation);
    }

    static String sentence(String m) {
        String s = m == null || m.isBlank() ? "The change could not be proposed" : m.strip();
        s = Character.toUpperCase(s.charAt(0)) + s.substring(1);
        return s.endsWith(".") ? s : s + ".";
    }
}
