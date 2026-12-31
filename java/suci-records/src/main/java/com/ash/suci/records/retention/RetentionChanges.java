// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.retention;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.records.RecordsVocabulary;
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
 * The maker-checker kinds of retention (S17 §0, §4): {@code retention.schedule.set} (a new schedule, or a new version of one: the current
 * version is closed in transaction time and the next written, so an item keeps the version it was made under) and {@code retention.bind} (a
 * schedule bound to a node, replacing the node's binding). Proposed and approved with retention.manage; each row written carries the change,
 * which the schema checks is an approved change of its kind (records_change_check). Stateless.
 */
public final class RetentionChanges {

    private RetentionChanges() {
    }

    public static ChangeHandler scheduleSet(RecordsStore store) {
        return new ScheduleSet(store);
    }

    public static ChangeHandler bind(RecordsStore store) {
        return new Bind(store);
    }

    /** Both handlers. */
    public static List<ChangeHandler> all(RecordsStore store) {
        return List.of(scheduleSet(store), bind(store));
    }

    abstract static class Base implements ChangeHandler {
        final RecordsStore store;

        Base(RecordsStore store) {
            this.store = store;
        }

        @Override
        public String proposePermission() {
            return RecordsVocabulary.RETENTION_MANAGE;
        }

        @Override
        public String approvePermission() {
            return RecordsVocabulary.RETENTION_MANAGE;
        }

        @Override
        public Optional<String> subject(String payloadJson) {
            return Optional.empty();
        }
    }

    static final class ScheduleSet extends Base {
        ScheduleSet(RecordsStore store) {
            super(store);
        }

        @Override
        public String kind() {
            return RecordsVocabulary.CHANGE_RETENTION_SCHEDULE_SET;
        }

        @Override
        public CallNumber scope(String payloadJson) {
            read(payloadJson);
            return null;
        }

        static Map<String, String> read(String payloadJson) {
            Map<String, String> p = Payload.read(payloadJson);
            Payload.need(p, "code");
            DueDates.period(Payload.need(p, "period"));
            RetentionTrigger.valueOf(Payload.need(p, "trigger"));
            RetentionAction.valueOf(Payload.need(p, "action"));
            Payload.need(p, "citation");
            return p;
        }

        @Override
        public Description describe(Connection c, String payloadJson) throws SQLException {
            Map<String, String> p = read(payloadJson);
            String before = current(c, p.get("schedule"));
            String after = "{\"code\":" + q(p.get("code")) + ",\"period\":" + q(p.get("period")) + ",\"trigger\":" + q(p.get("trigger")) + ",\"action\":"
                    + q(p.get("action")) + ",\"citation\":" + q(p.get("citation")) + "}";
            return new Description((p.get("schedule") == null ? "A new retention schedule " : "A new version of retention schedule ") + p.get("code") + ": "
                    + p.get("period") + " from " + p.get("trigger").toLowerCase(java.util.Locale.ROOT) + ".", "{\"before\":" + before + ",\"after\":" + after + "}");
        }

        @Override
        public String basis(Connection c, String payloadJson) throws SQLException {
            Map<String, String> p = read(payloadJson);
            String id = p.get("schedule");
            String version = id == null ? "new" : RecordsStore.one(c, "SELECT version::text FROM retention_schedules WHERE schedule_id = ?::uuid AND tx_to IS NULL", id);
            if (id != null && version == null) {
                throw new IllegalArgumentException("there is no such schedule");
            }
            String clash = RecordsStore.one(c, "SELECT schedule_id::text FROM retention_schedules WHERE code = ? AND tx_to IS NULL", p.get("code"));
            return Digest.sha256(String.valueOf(id) + "|" + version + "|" + clash);
        }

        @Override
        public void apply(Connection c, String payloadJson, String approver) throws SQLException {
            Map<String, String> p = read(payloadJson);
            Applying a = ChangeHandler.applying(c);
            UUID id = p.get("schedule") == null ? UUID.randomUUID() : UUID.fromString(p.get("schedule"));
            int version = 1;
            if (p.get("schedule") != null) {
                String v = RecordsStore.one(c, "UPDATE retention_schedules SET tx_to = now() WHERE schedule_id = ? AND tx_to IS NULL RETURNING version::text", id);
                if (v == null) {
                    throw new IllegalStateException("the schedule changed since this was proposed");
                }
                version = Integer.parseInt(v) + 1;
            }
            if (RecordsStore.exists(c, "SELECT 1 FROM retention_schedules WHERE code = ? AND tx_to IS NULL", p.get("code"))) {
                throw new IllegalStateException("another schedule already has this code");
            }
            RecordsStore.exec(c, "INSERT INTO retention_schedules (schedule_id, version, code, record_class_iri, period, trigger, event_concept, action, citation, "
                    + "set_by, change_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", id, version, p.get("code"), p.get("recordClass"), p.get("period"), p.get("trigger"),
                    p.get("eventConcept"), p.get("action"), p.get("citation"), a.proposer(), a.changeId());
            store.audit(c, approver, "retention.schedule", id.toString(), "ALLOWED", "v" + version);
        }

        private static String current(Connection c, String id) throws SQLException {
            if (id == null) {
                return "null";
            }
            String json = RecordsStore.one(c, "SELECT json_build_object('code', code, 'period', period, 'trigger', trigger, 'action', action, 'citation', citation)::text "
                    + "FROM retention_schedules WHERE schedule_id = ?::uuid AND tx_to IS NULL", id);
            if (json == null) {
                throw new IllegalArgumentException("there is no such schedule");
            }
            return json;
        }
    }

    static final class Bind extends Base {
        Bind(RecordsStore store) {
            super(store);
        }

        @Override
        public String kind() {
            return RecordsVocabulary.CHANGE_RETENTION_BIND;
        }

        @Override
        public CallNumber scope(String payloadJson) {
            Map<String, String> p = Payload.read(payloadJson);
            schedule(p);
            try {
                return CallNumber.parse(Payload.need(p, "node"));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("there is no such node");
            }
        }

        static UUID schedule(Map<String, String> p) {
            try {
                return UUID.fromString(Payload.need(p, "schedule"));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("there is no such schedule");
            }
        }

        @Override
        public Description describe(Connection c, String payloadJson) throws SQLException {
            CallNumber node = scope(payloadJson);
            UUID s = schedule(Payload.read(payloadJson));
            String code = RecordsStore.one(c, "SELECT code FROM retention_schedules WHERE schedule_id = ? AND tx_to IS NULL", s);
            if (code == null) {
                throw new IllegalArgumentException("there is no such schedule");
            }
            String before = RecordsStore.one(c, "SELECT rs.code FROM retention_bindings b JOIN library_nodes n ON n.node_id = b.node_id JOIN retention_schedules rs "
                    + "ON rs.schedule_id = b.schedule_id AND rs.tx_to IS NULL WHERE n.ltree_path = ?::ltree AND b.tx_to IS NULL", node.ltree());
            return new Description("Bind retention schedule " + code + " at " + node + ".", "{\"before\":" + (before == null ? "null" : q(before)) + ",\"after\":"
                    + q(code) + "}");
        }

        @Override
        public String basis(Connection c, String payloadJson) throws SQLException {
            CallNumber node = scope(payloadJson);
            String now = RecordsStore.one(c, "SELECT b.schedule_id::text || '@' || b.tx_from::text FROM retention_bindings b JOIN library_nodes n ON n.node_id = b.node_id "
                    + "WHERE n.ltree_path = ?::ltree AND b.tx_to IS NULL", node.ltree());
            return Digest.sha256(node + "|" + now);
        }

        @Override
        public void apply(Connection c, String payloadJson, String approver) throws SQLException {
            CallNumber node = scope(payloadJson);
            UUID s = schedule(Payload.read(payloadJson));
            Applying a = ChangeHandler.applying(c);
            RecordsStore.Node n = RecordsStore.node(c, node);
            if (n == null) {
                throw new IllegalArgumentException("there is no such node");
            }
            if (!RecordsStore.exists(c, "SELECT 1 FROM retention_schedules WHERE schedule_id = ? AND tx_to IS NULL", s)) {
                throw new IllegalStateException("the schedule is no longer current");
            }
            RecordsStore.exec(c, "UPDATE retention_bindings SET tx_to = now() WHERE node_id = ? AND tx_to IS NULL", n.id());
            RecordsStore.exec(c, "INSERT INTO retention_bindings (node_id, schedule_id, set_by, change_id) VALUES (?, ?, ?, ?)", n.id(), s, a.proposer(), a.changeId());
            store.audit(c, approver, "retention.bind", node.toString(), "ALLOWED", null);
        }
    }

    static String q(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder b = new StringBuilder("\"");
        for (char ch : s.toCharArray()) {
            if (ch == '"' || ch == '\\') {
                b.append('\\').append(ch);
            } else if (ch < 0x20) {
                b.append(String.format("\\u%04x", (int) ch));
            } else {
                b.append(ch);
            }
        }
        return b.append('"').toString();
    }
}
