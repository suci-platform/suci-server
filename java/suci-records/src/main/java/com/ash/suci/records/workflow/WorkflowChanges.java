// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.workflow;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.store.Payload;
import com.ash.suci.records.store.RecordsStore;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code workflow.bind} (S17 §0, §7): payload {@code {"node","definition"}}, proposed with workflow.manage over the node and approved by a
 * second person with change.approve. Applying closes the node's current binding in transaction time and writes the new one, which carries the
 * change's id (the schema checks it is an approved change of this kind). Stateless.
 */
public final class WorkflowChanges implements ChangeHandler {

    private final RecordsStore store;

    public WorkflowChanges(RecordsStore store) {
        this.store = store;
    }

    @Override
    public String kind() {
        return RecordsVocabulary.CHANGE_WORKFLOW_BIND;
    }

    @Override
    public String proposePermission() {
        return RecordsVocabulary.WORKFLOW_MANAGE;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        return CallNumber.parse(Payload.need(Payload.read(payloadJson), "node"));
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.empty();
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        Map<String, String> p = Payload.read(payloadJson);
        CallNumber node = scope(payloadJson);
        UUID definition = definition(p);
        String named = RecordsStore.one(c, "SELECT code || ' v' || version FROM workflow_definitions WHERE definition_id = ?", definition);
        String steps = RecordsStore.one(c, "SELECT steps::text FROM workflow_definitions WHERE definition_id = ?", definition);
        if (named == null) {
            throw new IllegalArgumentException("there is no such workflow");
        }
        String before = current(c, node);
        return new Description("Review new Editions under " + node + " with the workflow " + named + ".",
                "{\"before\":{\"definition\":" + (before == null ? "null" : "\"" + before + "\"") + "},\"after\":{\"definition\":\"" + definition
                        + "\",\"steps\":" + steps + "}}");
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        CallNumber node = scope(payloadJson);
        String text = node.ltree() + "|" + current(c, node) + "|" + definition(Payload.read(payloadJson));
        return RecordsStore.one(c, "SELECT encode(sha256(convert_to(?, 'UTF8')), 'hex')", text);
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        RecordsStore.Node node = RecordsStore.node(c, scope(payloadJson));
        if (node == null) {
            throw new IllegalStateException("There is no such node.");
        }
        UUID definition = definition(Payload.read(payloadJson));
        Applying a = ChangeHandler.applying(c);
        RecordsStore.exec(c, "UPDATE workflow_bindings SET tx_to = clock_timestamp() WHERE node_id = ? AND tx_to IS NULL", node.id());
        RecordsStore.exec(c, "INSERT INTO workflow_bindings (node_id, definition_id, set_by, change_id) VALUES (?, ?, ?, ?)", node.id(), definition,
                a.proposer(), a.changeId());
        store.audit(c, approver, RecordsVocabulary.AUDIT_WORKFLOW, node.callNumber().toString(), "ALLOWED", kind());
    }

    private static UUID definition(Map<String, String> p) {
        try {
            return UUID.fromString(Payload.need(p, "definition"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("there is no such workflow");
        }
    }

    private static String current(Connection c, CallNumber node) throws SQLException {
        return RecordsStore.one(c, "SELECT b.definition_id FROM workflow_bindings b JOIN library_nodes n ON n.node_id = b.node_id "
                + "WHERE n.ltree_path = ?::ltree AND b.tx_to IS NULL", node.ltree());
    }
}
