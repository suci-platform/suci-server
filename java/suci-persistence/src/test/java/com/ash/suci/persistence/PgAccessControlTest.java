// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.core.access.Effect.ALLOW;
import static com.ash.suci.core.access.Effect.DENY;
import static com.ash.suci.core.access.Permission.CURATE;
import static com.ash.suci.core.access.Permission.READ;
import static com.ash.suci.core.access.Permission.WRITE;
import static com.ash.suci.core.access.PrincipalKind.GROUP;
import static com.ash.suci.core.access.PrincipalKind.USER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AccessException;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.RoleAssignment;
import com.ash.suci.core.directory.NodeType;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Library Cards and RBAC, bitemporal, on a real database: DENY wins, groups nest, history stays answerable, duties stay separate. */
class PgAccessControlTest {

    static final Instant T0 = Instant.parse("2027-01-01T00:00:00Z");
    static final Instant FEB = Instant.parse("2027-02-01T00:00:00Z");
    static final Instant T1 = Instant.parse("2027-03-01T00:00:00Z");
    static final Instant APR = Instant.parse("2027-04-01T00:00:00Z");
    static final Instant T2 = Instant.parse("2027-06-01T00:00:00Z");
    static final Instant JUL = Instant.parse("2027-07-01T00:00:00Z");

    static final CallNumber BANK = cn("o=Bank");
    static final CallNumber RISK = cn("ou=Risk,o=Bank");
    static final CallNumber CREDIT = cn("ou=Credit Risk,ou=Risk,o=Bank");
    static final CallNumber POLICY = cn("cn=Counterparty Credit Policy,ou=Credit Risk,ou=Risk,o=Bank");
    static final CallNumber MARKET = cn("cn=Market Risk Limits Policy,ou=Market Risk,ou=Risk,o=Bank");
    static final CallNumber BOARD = cn("ou=Board,o=Bank");
    static final CallNumber MINUTES = cn("cn=Board Minutes,ou=Minutes,ou=Board,o=Bank");

    static TestDatabase db;
    static AccessControl ac;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        dir.add(RISK, NodeType.WING, "Risk");
        dir.add(CREDIT, NodeType.STACK, "Credit Risk");
        dir.add(POLICY, NodeType.VOLUME, "Counterparty Credit Policy");
        dir.add(MARKET.parent(), NodeType.STACK, "Market Risk");
        dir.add(MARKET, NodeType.VOLUME, "Market Risk Limits Policy");
        dir.add(BOARD, NodeType.WING, "Board");
        dir.add(MINUTES.parent(), NodeType.STACK, "Minutes");
        dir.add(MINUTES, NodeType.VOLUME, "Board Minutes");
        ac = new PgAccessControl(db.ds);
        for (String u : List.of("priya", "marc", "elena", "dan", "omar", "kim", "admin", "rita", "walt", "vic", "root-admin", "cara", "nina", "nora")) {
            ac.addPrincipal(u, USER, u);
        }
        ac.addPrincipal("analysts", GROUP, "Analysts");
        ac.addPrincipal("risk-all", GROUP, "Everyone in Risk");
        ac.addMember("risk-all", "analysts", T0);          // nested: analysts ⊂ risk-all
        ac.addMember("analysts", "priya", T0);
        ac.grant(AclEntry.of(RISK, "risk-all", READ, ALLOW, T0, "admin", "Risk is open to Risk"));
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static CallNumber cn(String s) {
        return CallNumber.parse(s);
    }

    static AsOf at(Instant t) {
        return AsOf.valid(t);
    }

    @Test
    void aGrantToAGroupReachesMembersOfNestedGroupsAndOnlyItsSubtree() {
        CardScope s = ac.scope("priya", READ, at(FEB));
        assertTrue(s.identities().containsAll(List.of("priya", "analysts", "risk-all")));
        assertTrue(s.covers(POLICY));
        assertFalse(s.covers(MINUTES), "the Board is not under Risk");
        assertFalse(ac.can("priya", READ, POLICY, at(Instant.parse("2026-12-01T00:00:00Z"))), "nothing before the grant took effect");
        assertFalse(ac.can("priya", WRITE, POLICY, at(FEB)), "READ does not give WRITE");
    }

    @Test
    void denyWinsAndAppliesFromItsOwnDateOnly() {
        ac.addPrincipal("credit-blocked", GROUP, "Blocked from Credit");
        ac.addMember("credit-blocked", "dan", T0);
        ac.addMember("risk-all", "dan", T0);
        ac.grant(AclEntry.of(CREDIT, "credit-blocked", READ, DENY, T1, "admin", "wall"));
        assertTrue(ac.can("dan", READ, POLICY, at(FEB)), "before the DENY");
        assertFalse(ac.can("dan", READ, POLICY, at(APR)), "DENY wins over the group's ALLOW");
        assertTrue(ac.can("dan", READ, MARKET, at(APR)), "only the denied subtree is lost");
        CardScope s = ac.scope("dan", READ, at(APR));
        assertEquals(List.of(RISK), s.allowed());
        assertEquals(List.of(CREDIT), s.denied());
    }

    @Test
    void aDeniedReadAlsoDeniesWriteButADeniedWriteLeavesRead() {
        ac.grant(AclEntry.of(RISK, "omar", CURATE, ALLOW, T0, "admin", "curator of Risk"));
        assertTrue(ac.can("omar", WRITE, POLICY, at(FEB)), "CURATE includes WRITE and READ");
        ac.grant(AclEntry.of(CREDIT, "omar", WRITE, DENY, T0, "admin", "no writes to Credit"));
        assertTrue(ac.can("omar", READ, POLICY, at(FEB)));
        assertFalse(ac.can("omar", WRITE, POLICY, at(FEB)));
        assertFalse(ac.can("omar", CURATE, POLICY, at(FEB)), "a DENY of WRITE also denies what includes WRITE");
    }

    @Test
    void aLeaverLosesAccessFromTheEndDateWhileThePastStaysAnswerable() {
        ac.addMember("analysts", "kim", T0);
        ac.endMembership("analysts", "kim", T2);
        assertTrue(ac.can("kim", READ, POLICY, at(APR)));
        assertTrue(ac.scope("kim", READ, at(JUL)).isEmpty());
        assertThrows(AccessException.class, () -> ac.endMembership("analysts", "kim", JUL), "already ended");
    }

    @Test
    void aBackdatedCorrectionIsSeenOnlyByThoseAskingWithLaterKnowledge() throws InterruptedException {
        ac.addPrincipal("fiona", USER, "fiona");
        AclEntry g = ac.grant(AclEntry.of(RISK, "fiona", READ, ALLOW, T0, "admin", "granted"));
        Instant before = Instant.now();
        Thread.sleep(5);
        ac.endGrant(g.id(), FEB, "admin", "should have ended in February");
        assertTrue(ac.can("fiona", READ, POLICY, new AsOf(T1, before)), "as known before the correction");
        assertFalse(ac.can("fiona", READ, POLICY, at(T1)), "as known now");
        assertTrue(ac.can("fiona", READ, POLICY, at(Instant.parse("2027-01-15T00:00:00Z"))), "January is still covered");
        assertThrows(AccessException.class, () -> ac.endGrant(g.id(), FEB, "admin", "twice"), "a superseded line cannot be ended again");
    }

    @Test
    void rolesGrantContentThroughTheirPermissionsAndEndOnTheirDate() {
        RoleAssignment r = ac.assignRole("marc", "reader", RISK, T0, "admin");
        assertTrue(ac.can("marc", READ, POLICY, at(FEB)));
        assertFalse(ac.can("marc", WRITE, POLICY, at(FEB)));
        assertFalse(ac.can("marc", READ, MINUTES, at(FEB)));
        assertEquals(java.util.Set.of("content.read", "edition.compare", "librarian.ask", "shelf.create"), ac.permissionsAt("marc", POLICY, at(FEB)));
        ac.endRole(r.id(), T2, "admin");
        assertTrue(ac.can("marc", READ, POLICY, at(APR)));
        assertFalse(ac.can("marc", READ, POLICY, at(JUL)));
    }

    @Test
    void anAdministratorRoleGivesAdministrationButNoContent() {
        ac.assignRole("elena", "admin", BANK, T0, "admin");
        assertTrue(ac.permissionsAt("elena", MINUTES, at(FEB)).contains("acl.manage"));
        assertTrue(ac.scope("elena", READ, at(FEB)).isEmpty(), "administering is not reading");
    }

    @Test
    void separationOfDutiesRefusesConflictingRolesOverOverlappingScopes() {
        ac.addPrincipal("sam", USER, "sam");
        ac.assignRole("sam", "system-admin", BANK, T0, "admin");
        AccessException e = assertThrows(AccessException.class, () -> ac.assignRole("sam", "auditor", BOARD, T0, "admin"));
        assertTrue(e.getMessage().contains("separation of duties"), e.getMessage());
        assertThrows(AccessException.class, () -> ac.assignRole("sam", "key-custodian", RISK, T0, "admin"));
        ac.assignRole("sam", "reader", RISK, T0, "admin");               // no conflict
        assertThrows(AccessException.class, () -> ac.assignRole("sam", "no-such-role", RISK, T0, "admin"));
    }

    @Test
    void groupCyclesAndUnknownsAreRefused() {
        assertThrows(AccessException.class, () -> ac.addMember("analysts", "risk-all", T0), "risk-all already contains analysts");
        assertThrows(AccessException.class, () -> ac.addMember("priya", "marc", T0), "priya is not a group");
        assertThrows(AccessException.class, () -> ac.grant(AclEntry.of(cn("ou=Nowhere,o=Bank"), "priya", READ, ALLOW, T0, "admin", "x")));
        assertThrows(AccessException.class, () -> ac.grant(AclEntry.of(RISK, "ghost", READ, ALLOW, T0, "admin", "x")));
        assertThrows(AccessException.class, () -> ac.addPrincipal("priya", USER, "again"));
    }

    @Test
    void aWriteGrantAlsoGivesReadAndTheAccessExplorerListsTheLines() {
        ac.grant(AclEntry.of(BOARD, "priya", WRITE, ALLOW, T0, "admin", "secretary"));
        assertTrue(ac.can("priya", READ, MINUTES, at(FEB)));
        assertTrue(ac.aclLines("priya", at(FEB)).stream().anyMatch(l -> l.node().equals(BOARD) && l.permission() == WRITE));
    }

    /** Owner's rule: a person may hold reader, writer, curator or admin at any node of the hierarchy; each covers that node's subtree. */
    @Test
    void readerWriterAndAdminRolesAtAnyLevel() {
        ac.assignRole("rita", "reader", MINUTES, T0, "admin");                  // a Volume
        ac.assignRole("walt", "writer", CREDIT, T0, "admin");              // a Stack
        ac.assignRole("vic", "admin", RISK, T0, "admin");                  // a Wing
        AsOf now = at(T0.plusSeconds(10));                                       // known after the assignments were recorded
        assertTrue(ac.can("rita", READ, MINUTES, now));
        assertFalse(ac.can("rita", READ, POLICY, now), "only its own subtree");
        assertFalse(ac.can("rita", WRITE, MINUTES, now));
        assertTrue(ac.can("walt", WRITE, POLICY, now), "a Stack's role covers the Volumes under it");
        assertFalse(ac.can("walt", WRITE, MARKET, now));
        assertTrue(ac.permissionsAt("vic", POLICY, now).contains("acl.manage"));
        assertFalse(ac.permissionsAt("vic", MINUTES, now).contains("acl.manage"), "admin of Risk, not of Board");
    }

    /** Owner's rule: system-admin holds every right at every node. */
    @Test
    void systemAdminHoldsEveryRightEverywhere() {
        ac.assignRole("root-admin", "system-admin", BANK, T0, "admin");
        AsOf now = at(T0.plusSeconds(10));
        for (CallNumber n : List.of(BANK, RISK, CREDIT, POLICY, MARKET, BOARD, MINUTES)) {
            assertTrue(ac.can("root-admin", CURATE, n, now), "curate (so write and read) at " + n);
            assertTrue(ac.permissionsAt("root-admin", n, now).containsAll(List.of("acl.manage", "role.assign", "keys.manage", "cluster.operate", "audit.read")));
        }
    }

    @Test
    void eachNodeRoleIncludesTheOneBeforeAndAdminReadsNothing() {
        AsOf now;
        ac.assignRole("cara", "curator", RISK, T0, "admin");
        ac.assignRole("nina", "admin", RISK, T0, "admin");
        now = at(T0.plusSeconds(10));
        assertTrue(ac.can("cara", READ, POLICY, now) && ac.can("cara", WRITE, POLICY, now) && ac.can("cara", CURATE, POLICY, now));
        assertFalse(ac.can("nina", READ, POLICY, now), "an admin manages without reading (need-to-know)");
        assertEquals(com.ash.suci.core.access.RoleLevel.NODE, ac.roleLevel("admin"));
        assertEquals(com.ash.suci.core.access.RoleLevel.PLATFORM, ac.roleLevel("system-admin"));
        assertEquals(java.util.Set.of("admin"), ac.rolesAt("nina", POLICY, now));
    }

    @Test
    void noOneGrantsThemselvesARoleASecondPersonApproves() {
        assertThrows(AccessException.class, () -> ac.assignRole("nora", "reader", RISK, T0, "nora"), "four eyes");
        java.util.UUID change = ac.proposeRole("nora", "reader", RISK, "needs to read the Risk policies", "nora");
        assertThrows(AccessException.class, () -> ac.approveRole(change, "nora"), "not the proposer");
        java.util.UUID forOther = ac.proposeRole("cara", "reader", RISK, "x", "nora");
        assertThrows(AccessException.class, () -> ac.approveRole(forOther, "cara"), "not the person receiving it");
        RoleAssignment r = ac.approveRole(change, "omar");
        assertEquals("omar", r.grantedBy());
        assertTrue(ac.can("nora", READ, POLICY, at(Instant.now().plusSeconds(1))));
        assertThrows(AccessException.class, () -> ac.approveRole(change, "omar"), "applied once");
    }

    @Test
    void anInstallationWideRoleAndItsHolders() {
        ac.assignRole("root-admin", "system-admin", null, T0, "admin");
        AsOf now = at(T0.plusSeconds(10));
        assertTrue(ac.holders("system-admin", now).contains("root-admin"));
        assertTrue(ac.can("root-admin", CURATE, MINUTES, now));
    }
}
