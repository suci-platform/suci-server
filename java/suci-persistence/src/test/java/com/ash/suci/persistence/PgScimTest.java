// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** SCIM's store: what it may touch, the leaver in one transaction, and the held membership. */
class PgScimTest {

    static final CallNumber CREDIT = CallNumber.parse("ou=Credit,o=Bank");
    static TestDatabase db;
    static PgScim scim;
    static PgAccessControl ac;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        var dir = new PgDirectory(db.ds);
        dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        dir.add(CREDIT, NodeType.WING, "Credit");
        ac = new PgAccessControl(db.ds);
        ac.addPrincipal("svc", PrincipalKind.SERVICE, "IdP client");
        ac.addPrincipal("admin1", PrincipalKind.USER, "An administrator");
        ac.addPrincipal("approver", PrincipalKind.USER, "A second person");
        scim = new PgScim(db.ds, "n1");
    }

    @AfterAll
    static void drop() throws SQLException {
        db.close();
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

    @Test
    void onlyAServiceHoldingTheRoleIsAProvisioner() {
        assertFalse(scim.provisioner("svc"));
        ac.assignRole("svc", "provisioner", null, Instant.now().minusSeconds(5), "setup");
        assertTrue(scim.provisioner("svc"));
        assertFalse(scim.provisioner("admin1"));
        assertFalse(scim.provisioner("nobody"));
        // the database itself keeps the right to a lone service
        assertThrows(RuntimeException.class, () -> ac.assignRole("admin1", "provisioner", null, Instant.now().minusSeconds(5), "setup"));
        assertThrows(RuntimeException.class, () -> ac.assignRole("svc", "reader", CREDIT, Instant.now().minusSeconds(5), "setup"));
    }

    @Test
    void scimSeesAndChangesOnlyWhatScimMade() throws Exception {
        assertTrue(scim.user("admin1").isEmpty());
        assertTrue(scim.users(Map.of("userName", "ADMIN1"), 1, 10).items().isEmpty());
        assertEquals(404, assertThrows(PgScim.Refusal.class, () -> scim.updateUser("svc", "admin1", Map.of("displayName", "Taken"))).status());
        assertEquals(404, assertThrows(PgScim.Refusal.class, () -> scim.deleteUser("svc", "admin1")).status());
        assertEquals("An administrator", value("SELECT display_name FROM principals WHERE principal_id = 'admin1'"));
        assertEquals("DENIED", value("SELECT outcome FROM audit_log WHERE action = 'scim.user.delete' AND target = 'admin1'"));
        var u = scim.createUser("svc", "oid-x", "Xavier@Bank.com", null, "x@bank.com", true);
        assertEquals("Xavier@Bank.com", u.displayName());
        assertEquals(409, assertThrows(PgScim.Refusal.class, () -> scim.createUser("svc", null, "xavier@bank.com", null, null, true)).status());
        assertEquals(1, scim.users(Map.of("userName", "XAVIER@BANK.COM"), 1, 10).total());
        assertEquals(400, assertThrows(PgScim.Refusal.class, () -> scim.groups(Map.of("userName", "x"), 1, 1)).status());
    }

    @Test
    void aLeaverEndsEverythingInOneTransactionAndThePastStaysAnswerable() throws Exception {
        var u = scim.createUser("svc", "oid-l", "leaver@bank.com", null, null, true).id();
        String g = scim.createGroup("svc", null, "Team", List.of(u)).group().id();
        ac.addPrincipal("lbot", PrincipalKind.AGENT, "Leaver's agent");
        ac.assignRole(u, "reader", CREDIT, Instant.now().minusSeconds(60), "setup");
        ac.grant(new AclEntry(null, CREDIT, u, Permission.WRITE, Effect.ALLOW, Instant.now().minusSeconds(60), null, "setup", "t"));
        ac.assignRole(g, "curator", CREDIT, Instant.now().minusSeconds(60), "setup");
        ac.assignRole(u, "admin", CREDIT, Instant.now().plusSeconds(3600), "setup");           // a future-dated role
        var people = new PgPeople(db.ds);
        people.issueKey(u, "cli", 5, u);
        people.issueKey("lbot", "bot", 5, u);
        try (Connection c = db.ds.getConnection(); var st = c.createStatement()) {
            st.execute("INSERT INTO auth_sessions (session_id, principal_id, expires_at) VALUES ('s-" + u + "', '" + u + "', now() + interval '1 hour')");
        }
        long acl0 = Long.parseLong(value("SELECT epoch FROM cache_epochs WHERE cache_name = 'acl'"));
        Thread.sleep(30);
        Instant before = Instant.now();
        Thread.sleep(30);
        assertTrue(ac.permissionsAt(u, CREDIT, AsOf.now()).contains("content.curate"));

        scim.updateUser("svc", u, Map.of("active", false));

        assertFalse(people.person(u).orElseThrow().active());
        assertEquals("0", value("SELECT count(*) FROM auth_sessions WHERE principal_id = ? AND ended_at IS NULL", u));
        assertEquals("0", value("SELECT count(*) FROM access_keys WHERE principal_id = ? AND revoked_at IS NULL", u));
        assertEquals("false", value("SELECT active::text FROM principals WHERE principal_id = 'lbot'"));
        assertTrue(ac.permissionsAt(u, CREDIT, AsOf.now()).isEmpty());
        assertTrue(ac.scope(u, Permission.READ, AsOf.now()).allowed().isEmpty());
        var then = ac.permissionsAt(u, CREDIT, new AsOf(before, Instant.now()));
        assertTrue(then.contains("content.read") && then.contains("content.write") && then.contains("content.curate"), then.toString());
        assertEquals("0", value("SELECT count(*) FROM role_assignments WHERE principal_id = ? AND tx_to IS NULL AND (valid_to IS NULL OR valid_to > now())", u));
        assertEquals("0", value("SELECT count(*) FROM library_acl_history WHERE principal_id = ? AND tx_to IS NULL AND (valid_to IS NULL OR valid_to > now())", u));
        assertTrue(Long.parseLong(value("SELECT epoch FROM cache_epochs WHERE cache_name = 'acl'")) > acl0);
        assertEquals("ALLOWED", value("SELECT outcome FROM audit_log WHERE action = 'scim.user.leave' AND target = ? AND detail->>'source' = 'SCIM'", u));

        scim.updateUser("svc", u, Map.of("active", true));
        assertTrue(ac.permissionsAt(u, CREDIT, AsOf.now()).isEmpty());
        assertEquals("0", value("SELECT count(*) FROM access_keys WHERE principal_id = ? AND revoked_at IS NULL", u));
        assertTrue(scim.group(g).orElseThrow().members().isEmpty());
    }

    @Test
    void aFailedChangeLeavesNothingBehindAndIsAuditedFailedOrDenied() throws Exception {
        var u = scim.createUser("svc", null, "atomic@bank.com", null, null, true).id();
        String before = value("SELECT scim_version FROM principals WHERE principal_id = ?", u);
        assertThrows(PgScim.Refusal.class, () -> scim.updateUser("svc", u, Map.of("displayName", "New Name", "active", "yes")));
        assertEquals("atomic@bank.com", value("SELECT display_name FROM principals WHERE principal_id = ?", u));
        assertEquals(before, value("SELECT scim_version FROM principals WHERE principal_id = ?", u));
        assertEquals("0", value("SELECT count(*) FROM audit_log WHERE outcome NOT IN ('ALLOWED','DENIED','FAILED')"));
    }

    @Test
    void joiningAGroupWithAPlatformRoleIsHeldAndAnotherPersonDecides() throws Exception {
        var u = scim.createUser("svc", null, "held@bank.com", null, null, true).id();
        String g = scim.createGroup("svc", null, "Auditors", List.of()).group().id();
        ac.assignRole(g, "auditor", null, Instant.now().minusSeconds(5), "setup");
        var r = scim.updateGroup("svc", g, Map.of(), List.of(PgScim.MemberOp.add(List.of(u))));
        assertEquals(1, r.pending().size());
        assertTrue(r.group().members().isEmpty());
        assertEquals(1, scim.pending().stream().filter(p -> p.member().equals(u)).count());
        assertEquals(403, assertThrows(PgScim.Refusal.class, () -> scim.decide(r.pending().get(0), u, true)).status());
        scim.decide(r.pending().get(0), "approver", true);
        assertEquals(List.of(u), scim.group(g).orElseThrow().members());
        assertEquals(404, assertThrows(PgScim.Refusal.class, () -> scim.decide(r.pending().get(0), "approver", true)).status());
        // a nested group that sits inside a platform group counts too
        String inner = scim.createGroup("svc", null, "Inner", List.of()).group().id();
        ac.addMember(g, inner, Instant.now().minusSeconds(1));
        var v = scim.createUser("svc", null, "held2@bank.com", null, null, true).id();
        assertEquals(1, scim.updateGroup("svc", inner, Map.of(), List.of(PgScim.MemberOp.add(List.of(v)))).pending().size());
        // a rejected one never applies
        var w = scim.createUser("svc", null, "held3@bank.com", null, null, true).id();
        var rr = scim.updateGroup("svc", g, Map.of(), List.of(PgScim.MemberOp.add(List.of(w))));
        scim.decide(rr.pending().get(0), "approver", false);
        assertFalse(scim.group(g).orElseThrow().members().contains(w));
    }

    @Test
    void aHandMadeMembershipIsNotTheIdpsToEnd() throws Exception {
        var u = scim.createUser("svc", null, "manual@bank.com", null, null, true).id();
        String g = scim.createGroup("svc", null, "Mixed", List.of()).group().id();
        ac.addMember(g, u, Instant.now().minusSeconds(5));
        scim.updateGroup("svc", g, Map.of(), List.of(PgScim.MemberOp.add(List.of(u)), PgScim.MemberOp.remove(List.of(u))));
        assertEquals("1", value("SELECT count(*) FROM group_members WHERE group_id = ? AND member_id = ? AND source = 'MANUAL' AND tx_to IS NULL AND valid_to IS NULL", g, u));
    }

    @Test
    void anAgentAndItsSponsorAreOnePersonForFourEyes() throws Exception {
        var people = new PgPeople(db.ds);
        ac.addPrincipal("sam", PrincipalKind.USER, "Sam");
        ac.addPrincipal("tess", PrincipalKind.USER, "Tess");
        assertTrue(people.add("sam-bot", "AGENT", "Sam's agent", null, "sam"));
        assertFalse(people.add("sam-bot", "AGENT", "again", null, "sam"), "the id is taken");
        assertThrows(PgPeople.Refused.class, () -> people.add("x-user", "USER", "X", null, "sam"), "only an agent has a sponsor");
        ac.addPrincipal("old-bot", PrincipalKind.AGENT, "Made before sponsors were recorded");
        people.issueKey("old-bot", "bot", 5, "tess");
        assertTrue(people.samePerson("sam", "sam"));
        assertTrue(people.samePerson("sam", "sam-bot") && people.samePerson("sam-bot", "sam"), "sponsor, both ways");
        assertTrue(people.samePerson("old-bot", "tess") && people.samePerson("tess", "old-bot"), "the key issuer stands in for a sponsor");
        assertFalse(people.samePerson("sam", "tess"));
        assertFalse(people.samePerson("sam-bot", "old-bot"));
        assertFalse(people.samePerson("sam-bot", "tess"));

        // a held membership: the joiner's agent may not approve it, nor may the joiner
        var u = scim.createUser("svc", null, "sponsored@bank.com", null, null, true).id();
        assertTrue(people.add(u + "-bot", "AGENT", "Their agent", null, u));
        String g = scim.createGroup("svc", null, "Custodians", List.of()).group().id();
        ac.assignRole(g, "key-custodian", null, Instant.now().minusSeconds(5), "setup");
        var r = scim.updateGroup("svc", g, Map.of(), List.of(PgScim.MemberOp.add(List.of(u))));
        assertEquals(403, assertThrows(PgScim.Refusal.class, () -> scim.decide(r.pending().get(0), u + "-bot", true)).status());
        assertEquals("DENIED", value("SELECT outcome FROM audit_log WHERE action = 'scim.member.approve' AND principal_id = ?", u + "-bot"));
        assertEquals("PROPOSED", value("SELECT state FROM admin_changes WHERE change_id = ?", r.pending().get(0)));
    }

    @Test
    void aLeaverTakesTheirSponsoredAgentsAndTheirPendingChangesWithThem() throws Exception {
        var people = new PgPeople(db.ds);
        var u = scim.createUser("svc", null, "goes@bank.com", null, null, true).id();
        ac.addPrincipal("stays", PrincipalKind.USER, "Stays");
        assertTrue(people.add("goes-bot", "AGENT", "Sponsored, no key", null, u));
        assertTrue(people.add("other-bot", "AGENT", "Someone else's", null, "stays"));
        people.issueKey("other-bot", "bot", 5, u);                    // a key the leaver issued does not make them its sponsor
        // pending: one the leaver proposed, one that would give the leaver a role, a held membership, and one that is not theirs
        var proposed = ac.proposeRole("stays", "reader", CREDIT, "the leaver proposed it", u);
        var forThem = ac.proposeRole(u, "auditor", null, "for the leaver", "admin1");
        String g = scim.createGroup("svc", null, "Leaver's auditors", List.of()).group().id();
        ac.assignRole(g, "auditor", null, Instant.now().minusSeconds(5), "setup");
        var held = scim.updateGroup("svc", g, Map.of(), List.of(PgScim.MemberOp.add(List.of(u)))).pending().get(0);
        var unrelated = ac.proposeRole("stays", "writer", CREDIT, "nothing to do with the leaver", "admin1");

        scim.updateUser("svc", u, Map.of("active", false));

        assertEquals("false", value("SELECT active::text FROM principals WHERE principal_id = 'goes-bot'"), "sponsored: suspended");
        assertEquals("true", value("SELECT active::text FROM principals WHERE principal_id = 'other-bot'"), "sponsored by someone who stays");
        for (var change : List.of(proposed, forThem, held)) {
            assertEquals("WITHDRAWN the person left", value("SELECT state || ' ' || decision_note FROM admin_changes WHERE change_id = ?", change));
        }
        assertEquals("PROPOSED", value("SELECT state FROM admin_changes WHERE change_id = ?", unrelated));
        assertThrows(RuntimeException.class, () -> ac.approveRole(forThem, "approver"), "nobody approves a leaver into a role afterwards");
        assertTrue(scim.pending().stream().noneMatch(p -> p.changeId().equals(held)));
    }

    @Test
    void aProvisionerIsMadeWithItsProposalOrNotAtAll() throws Exception {
        var change = scim.createProvisioner("admin1", "entra-a");
        assertEquals("SERVICE", value("SELECT kind FROM principals WHERE principal_id = 'entra-a'"));
        assertEquals("role.assign provisioner PROPOSED", value("SELECT kind || ' ' || (payload->>'role') || ' ' || state FROM admin_changes WHERE change_id = ?",
                change));
        assertTrue(scim.provisionerOrProposed("entra-a"));
        assertFalse(scim.provisioner("entra-a"), "proposed is not approved");
        String before = value("SELECT count(*) FROM admin_changes");
        assertEquals(409, assertThrows(PgScim.Refusal.class, () -> scim.createProvisioner("admin1", "approver")).status());
        assertEquals(before, value("SELECT count(*) FROM admin_changes"), "a refused name leaves no proposal behind");
        assertEquals("USER", value("SELECT kind FROM principals WHERE principal_id = 'approver'"));
        assertFalse(scim.provisionerOrProposed("approver"));
        assertFalse(scim.provisionerOrProposed("nobody"));
    }
}
