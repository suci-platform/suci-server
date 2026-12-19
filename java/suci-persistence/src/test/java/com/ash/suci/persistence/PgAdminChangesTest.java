// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.core.directory.NodeType;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Maker-checker's store: four eyes by person, scope, basis, expiry, one decision, visibility and the audit trail of every transition. */
class PgAdminChangesTest {

    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), VAULT = CallNumber.parse("o=Vault");
    static TestDatabase db;
    static PgAccessControl ac;
    static PgAdminChanges changes;
    static final AtomicReference<ChangeHandler.Applying> seen = new AtomicReference<>();

    /** A kind declared elsewhere (as lane C's graph kinds are): the store takes any handler it is given. */
    static final class Probe implements ChangeHandler {
        public String kind() {
            return "test.probe";
        }

        public CallNumber scope(String payloadJson) {
            return RISK;
        }

        public Optional<String> subject(String payloadJson) {
            return Optional.empty();
        }

        public Description describe(Connection c, String payloadJson) {
            return new Description("Probe", "{\"before\":{},\"after\":{\"probe\":true}}");
        }

        public String basis(Connection c, String payloadJson) {
            return "0".repeat(64);
        }

        public void apply(Connection c, String payloadJson, String approver) throws SQLException {
            seen.set(ChangeHandler.applying(c));
        }
    }

    /** A kind whose proposer needs graph.manage at the node (as lane C's graph.domain.* kinds), and whose apply can refuse either way. */
    static final class Guarded implements ChangeHandler {
        public String kind() {
            return "test.guarded";
        }

        @Override
        public String proposePermission() {
            return "graph.manage";
        }

        public CallNumber scope(String payloadJson) {
            return RISK;
        }

        public Optional<String> subject(String payloadJson) {
            return Optional.empty();
        }

        public Description describe(Connection c, String payloadJson) {
            return new Description("Guarded", "{\"before\":{},\"after\":{}}");
        }

        public String basis(Connection c, String payloadJson) {
            return "1".repeat(64);
        }

        public void apply(Connection c, String payloadJson, String approver) {
            if (payloadJson.contains("state")) {
                throw new IllegalStateException("the KG is already defined");
            }
            if (payloadJson.contains("payload")) {
                throw new IllegalArgumentException("the slug is not allowed");
            }
        }
    }

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        var dir = new PgDirectory(db.ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        dir.add(RISK, NodeType.WING, "Risk");
        dir.add(VAULT, NodeType.LIBRARY, "Vault");
        ac = new PgAccessControl(db.ds);
        Instant past = Instant.now().minusSeconds(60);
        for (String p : List.of("maker", "checker", "vault-checker", "global-checker", "ann", "ben", "cal", "dee", "eve", "fay", "gus")) {
            ac.addPrincipal(p, PrincipalKind.USER, p);
        }
        ac.addPrincipal("checker-bot", PrincipalKind.AGENT, "checker's agent");
        ac.addPrincipal("risk-team", PrincipalKind.GROUP, "Risk team");
        ac.addMember("risk-team", "checker", past);
        ac.assignRole("maker", "admin", BANK, past, "setup");
        ac.assignRole("checker", "compliance-officer", BANK, past, "setup");
        ac.assignRole("vault-checker", "compliance-officer", VAULT, past, "setup");
        ac.assignRole("global-checker", "compliance-officer", null, past, "setup");
        ac.assignRole("checker-bot", "compliance-officer", BANK, past, "setup");
        ac.assignRole("dee", "admin", RISK, past, "setup");
        exec("UPDATE principals SET sponsor = 'checker' WHERE principal_id = 'checker-bot'");
        changes = new PgAdminChanges(db.ds, List.of(new RoleAssignChange(), new ScimMemberAddChange(), new SettingChange(), new Probe(), new Guarded()), "n1", true);
    }

    @AfterAll
    static void drop() throws SQLException {
        db.close();
    }

    static void exec(String sql, Object... args) throws SQLException {
        try (Connection c = db.ds.getConnection(); var ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            ps.execute();
        }
    }

    static String value(String sql, Object... args) throws SQLException {
        try (Connection c = db.ds.getConnection(); var ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (var rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    static UUID grant(String who, String role, CallNumber at) {
        return changes.propose(RoleAssignChange.KIND, RoleAssignChange.payload(who, role, at), "needs it for the quarter", "maker");
    }

    static int status(Runnable r) {
        return assertThrows(PgAdminChanges.Refusal.class, r::run).status();
    }

    @Test
    void aGrantIsRecordedWithItsScopeSubjectDiffAndBasisAndAppliedOnlyBySomeoneElseWhoCoversIt() throws Exception {
        UUID id = grant("ann", "reader", RISK);
        assertEquals(RISK.ltree(), value("SELECT scope_path::text FROM admin_changes WHERE change_id = ?", id));
        assertEquals("ann", value("SELECT subject_principal FROM admin_changes WHERE change_id = ?", id));
        assertTrue(value("SELECT summary FROM admin_changes WHERE change_id = ?", id).startsWith("Grant reader to ann at ou=Risk,o=Bank"));
        assertTrue(value("SELECT diff->'after'->>'roles' FROM admin_changes WHERE change_id = ?", id).contains("reader @ ou=Risk,o=Bank"));
        assertTrue(value("SELECT basis_sha256 FROM admin_changes WHERE change_id = ?", id).matches("[0-9a-f]{64}"));
        assertEquals("ALLOWED", value("SELECT outcome FROM audit_log WHERE action = 'change.propose' AND target = ?", id.toString()));

        assertEquals(403, status(() -> changes.approve(id, "maker", null, null)), "not the proposer");
        assertEquals(404, status(() -> changes.approve(id, "vault-checker", null, null)), "change.approve elsewhere does not cover it: not even visible");
        assertEquals(404, status(() -> changes.approve(id, "ben", null, null)), "no change.approve at all");
        assertEquals(404, status(() -> changes.approve(id, "checker", null, "setting.change")), "the old per-kind URL finds only its own kind");
        assertFalse(ac.rolesAt("ann", RISK, AsOf.now()).contains("reader"));

        var done = changes.approve(id, "checker", "checked with the line manager", null);
        assertEquals("APPLIED", done.change().state());
        assertEquals("checker", done.change().decidedBy());
        assertEquals("checked with the line manager", done.change().decisionNote());
        assertTrue(ac.rolesAt("ann", RISK, AsOf.now()).contains("reader"));
        assertEquals(id.toString(), value("SELECT change_id::text FROM role_assignments WHERE principal_id = 'ann' AND role_id = 'reader'"));
        assertEquals(409, status(() -> changes.approve(id, "global-checker", null, null)), "decided once");
        assertEquals("ALLOWED", value("SELECT outcome FROM audit_log WHERE action = 'change.approve' AND target = ? AND principal_id = 'checker' "
                + "ORDER BY audit_id DESC LIMIT 1", id.toString()));
        assertEquals("DENIED", value("SELECT outcome FROM audit_log WHERE action = 'change.approve' AND target = ? AND principal_id = 'maker'", id.toString()));
    }

    @Test
    void theSubjectTheirAgentAndMembersOfASubjectGroupNeverApprove() throws Exception {
        UUID forChecker = grant("checker", "reader", RISK);
        assertEquals(403, status(() -> changes.approve(forChecker, "checker", null, null)), "the subject");
        assertEquals(404, status(() -> changes.approve(forChecker, "checker-bot", null, null)), "an agent never decides, whatever its roles");
        assertEquals("PROPOSED", value("SELECT state FROM admin_changes WHERE change_id = ?", forChecker));
        UUID forBot = grant("checker-bot", "reader", RISK);
        assertEquals(403, status(() -> changes.approve(forBot, "checker", null, null)), "the sponsor of the agent receiving it is the same person");
        UUID forTeam = grant("risk-team", "writer", RISK);
        assertEquals(403, status(() -> changes.approve(forTeam, "checker", null, null)), "a member of the group receiving the role");
        assertFalse(changes.view(forTeam, "checker").orElseThrow().you().approve());
        assertEquals("APPLIED", changes.approve(forTeam, "global-checker", null, null).change().state());
    }

    @Test
    void aChangedBasisIsStaleAndFails() throws Exception {
        UUID id = grant("ben", "reader", RISK);
        ac.assignRole("ben", "writer", BANK, Instant.now().minusSeconds(1), "someone else");
        var e = assertThrows(PgAdminChanges.Refusal.class, () -> changes.approve(id, "checker", null, null));
        assertEquals(409, e.status());
        assertTrue(e.stale() && e.getMessage().startsWith("STALE"), e.getMessage());
        assertEquals("FAILED", value("SELECT state FROM admin_changes WHERE change_id = ?", id));
        assertTrue(value("SELECT failure FROM admin_changes WHERE change_id = ?", id).startsWith("STALE"));
        assertEquals("FAILED", value("SELECT outcome FROM audit_log WHERE action = 'change.approve' AND target = ?", id.toString()));
        assertFalse(ac.rolesAt("ben", RISK, AsOf.now()).contains("reader"));
    }

    @Test
    void aChangeThatCannotBeAppliedIsRecordedFailedWithOneSentence() throws Exception {
        UUID id = grant("dee", "auditor", null);              // dee administers Risk: admin and auditor are separated duties
        var e = assertThrows(PgAdminChanges.Refusal.class, () -> changes.approve(id, "global-checker", null, null));
        assertEquals(409, e.status());
        assertEquals("FAILED", value("SELECT state FROM admin_changes WHERE change_id = ?", id));
        assertTrue(value("SELECT failure FROM admin_changes WHERE change_id = ?", id).startsWith("separation of duties"));
        assertNull(value("SELECT 1 FROM role_assignments WHERE principal_id = 'dee' AND role_id = 'auditor'"));
    }

    @Test
    void aPlatformRoleNeedsAnApproverOverTheWholeInstallation() {
        UUID id = grant("cal", "auditor", null);
        assertEquals(404, status(() -> changes.approve(id, "checker", null, null)), "change.approve over one Library does not reach the installation");
        assertEquals("APPLIED", changes.approve(id, "global-checker", null, null).change().state());
    }

    @Test
    void anExpiredChangeIsNeverApproved() throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO admin_changes (change_id, kind, payload, proposed_by, reason, proposed_at, expires_at, scope_path, subject_principal, summary, diff, "
                + "basis_sha256) VALUES (?, 'role.assign', ?::jsonb, 'maker', 'old', now() - interval '8 days', now() - interval '1 day', ?::ltree, 'eve', "
                + "'Grant reader to eve', '{}', ?)", id, RoleAssignChange.payload("eve", "reader", RISK), RISK.ltree(), "a".repeat(64));
        assertEquals(409, status(() -> changes.approve(id, "checker", null, null)));
        assertEquals("EXPIRED", value("SELECT state FROM admin_changes WHERE change_id = ?", id));
        assertEquals("ALLOWED", value("SELECT outcome FROM audit_log WHERE action = 'change.expire' AND target = ?", id.toString()));
        assertThrows(SQLException.class, () -> exec("UPDATE admin_changes SET state = 'APPLIED', decided_by = 'checker', decided_at = now() WHERE change_id = ?", id),
                "the database refuses it too");
    }

    @Test
    void rejectingNeedsAReasonAndWithdrawingIsTheProposersOnly() throws Exception {
        UUID id = grant("fay", "reader", RISK);
        assertEquals(400, status(() -> changes.reject(id, "checker", "no", null)));
        assertEquals(403, status(() -> changes.reject(id, "maker", "I changed my mind about it", null)), "the proposer withdraws instead");
        assertEquals("REJECTED", changes.reject(id, "checker", "not justified by the ticket", null).change().state());
        assertEquals("not justified by the ticket", value("SELECT decision_note FROM admin_changes WHERE change_id = ?", id));
        assertEquals(409, status(() -> changes.withdraw(id, "maker")));

        UUID other = grant("fay", "writer", RISK);
        assertEquals(403, status(() -> changes.withdraw(other, "checker")));
        var w = changes.withdraw(other, "maker");
        assertEquals("WITHDRAWN", w.change().state());
        assertNull(w.change().decidedBy());
        assertEquals("ALLOWED", value("SELECT outcome FROM audit_log WHERE action = 'change.withdraw' AND target = ? AND principal_id = 'maker'", other.toString()));
        assertEquals("DENIED", value("SELECT outcome FROM audit_log WHERE action = 'change.withdraw' AND target = ? AND principal_id = 'checker'", other.toString()));
    }

    @Test
    void aChangeExistsOnlyForItsProposerAndThoseWhoCouldApproveIt() {
        UUID id = grant("gus", "reader", RISK);
        assertTrue(changes.view(id, "gus").isEmpty(), "the subject does not see it");
        assertTrue(changes.view(id, "vault-checker").isEmpty());
        var mine = changes.view(id, "maker").orElseThrow();
        assertFalse(mine.you().approve());
        assertTrue(mine.you().withdraw());
        var theirs = changes.view(id, "checker").orElseThrow();
        assertTrue(theirs.you().approve() && theirs.you().reject() && !theirs.you().withdraw());
        assertNotNull(theirs.change().diffJson());
        assertTrue(changes.list("vault-checker", "PROPOSED", null, false).stream().noneMatch(v -> v.change().changeId().equals(id)));
        assertTrue(changes.list("checker", "PROPOSED", null, false).stream().anyMatch(v -> v.change().changeId().equals(id)));
        assertTrue(changes.list("maker", null, null, true).stream().allMatch(v -> v.change().proposer().equals("maker")));
        assertTrue(changes.list("checker", null, null, true).isEmpty());
        assertEquals(400, status(() -> changes.list("checker", "MAYBE", null, false)));
    }

    @Test
    void aSettingIsAppliedWithItsProposerAndChangeId() throws Exception {
        UUID id = changes.propose(SettingChange.KIND, SettingChange.payload("suci.cluster.heartbeat-seconds", "7"), "faster failover", "maker");
        assertEquals(404, status(() -> changes.approve(id, "checker", null, null)), "a setting reaches the whole installation");
        changes.approve(id, "global-checker", null, null);
        assertEquals("7|maker|global-checker|" + id, value("SELECT value || '|' || proposed_by || '|' || approved_by || '|' || change_id FROM config_overrides "
                + "WHERE key = 'suci.cluster.heartbeat-seconds' AND tx_to IS NULL"));
        assertEquals(400, status(() -> changes.propose(SettingChange.KIND, "{\"key\":\"spring.x\",\"value\":\"1\"}", null, "maker")));
        assertEquals(400, status(() -> changes.propose("no.such.kind", "{}", null, "maker")));
        assertEquals(404, status(() -> changes.propose(RoleAssignChange.KIND, RoleAssignChange.payload("nobody", "reader", RISK), null, "maker")));
    }

    @Test
    void anyHandlerIsPickedUpAndSeesItsChangeAndProposer() {
        UUID id = changes.propose("test.probe", "{}", "a kind from elsewhere", "maker");
        changes.approve(id, "checker", null, null);
        assertEquals(new ChangeHandler.Applying(id, "maker"), seen.get());
        assertThrows(IllegalStateException.class, () -> new PgAdminChanges(db.ds, List.of(new Probe(), new Probe()), "n1", true));
    }

    @Test
    void withTheDevelopmentSwitchOffChangeApproveAnywhereIsEnough() {
        PgAdminChanges loose = new PgAdminChanges(db.ds, List.of(new RoleAssignChange()), "n1", false);
        UUID id = loose.propose(RoleAssignChange.KIND, RoleAssignChange.payload("eve", "auditor", null), "dev", "maker");
        assertEquals(403, status(() -> loose.approve(id, "maker", null, null)), "four eyes still hold");
        assertEquals("APPLIED", loose.approve(id, "vault-checker", null, null).change().state());
    }

    @Test
    void theOldProposersRecordTheNewColumnsToo() throws Exception {
        UUID id = ac.proposeRole("cal", "reader", RISK, "via the old interface", "cal");
        assertEquals("cal", value("SELECT subject_principal FROM admin_changes WHERE change_id = ?", id));
        assertNotNull(value("SELECT basis_sha256 FROM admin_changes WHERE change_id = ?", id));
        assertEquals(403, status(() -> changes.approve(id, "cal", null, null)));
        assertEquals("APPLIED", changes.approve(id, "checker", null, null).change().state());
    }

    @Test
    void aHandlerNamesThePermissionItsProposerNeedsAndItsRefusalsFailTheChange() throws Exception {
        assertEquals(403, status(() -> changes.propose("test.guarded", "{}", "x", "checker")), "compliance holds no graph.manage");
        assertEquals("DENIED", value("SELECT outcome FROM audit_log WHERE action = 'change.propose' AND principal_id = 'checker' AND target = 'test.guarded'"));
        UUID state = changes.propose("test.guarded", "{\"fail\":\"state\"}", "x", "maker");      // maker administers the Bank: graph.manage
        var e = assertThrows(PgAdminChanges.Refusal.class, () -> changes.approve(state, "checker", null, null));
        assertEquals(409, e.status());
        assertEquals("the KG is already defined", value("SELECT failure FROM admin_changes WHERE change_id = ?", state));
        UUID payload = changes.propose("test.guarded", "{\"fail\":\"payload\"}", "x", "maker");
        assertEquals(400, status(() -> changes.approve(payload, "checker", null, null)));
        assertEquals("FAILED", value("SELECT state FROM admin_changes WHERE change_id = ?", payload));
    }
}
