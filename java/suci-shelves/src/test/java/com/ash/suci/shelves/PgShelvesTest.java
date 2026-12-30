// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import static com.ash.suci.shelves.ShelfWorld.A;
import static com.ash.suci.shelves.ShelfWorld.B;
import static com.ash.suci.shelves.ShelfWorld.C;
import static com.ash.suci.shelves.ShelfWorld.CREDIT;
import static com.ash.suci.shelves.ShelfWorld.P1;
import static com.ash.suci.shelves.ShelfWorld.RISK;
import static com.ash.suci.shelves.ShelfWorld.S1;
import static com.ash.suci.shelves.ShelfWorld.SECRET;
import static com.ash.suci.shelves.ShelfWorld.bot;
import static com.ash.suci.shelves.ShelfWorld.cara;
import static com.ash.suci.shelves.ShelfWorld.olga;
import static com.ash.suci.shelves.ShelfWorld.rita;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Shelves end to end on PostgreSQL: per-reader membership (static, dynamic, hybrid, pins), the one 404, rule text for editors only, Study
 * Tables (lifetime, agents, expiry, as-of), shares, and the audit outcomes. Each test makes its own Shelves in one shared Library.
 */
class PgShelvesTest {

    static ShelfTestDatabase db;
    static ShelfWorld w;
    static PgShelves shelves;
    static UUID a1, a2, b1, c1, c2, c3, s1, p1, d1, d2;
    static final CallNumber HELD = CallNumber.parse("ou=Held,ou=Risk,o=Bank"), D = HELD.child("cn", "D");

    @BeforeAll
    static void build() throws SQLException {
        db = ShelfTestDatabase.create();
        w = new ShelfWorld(db.ds);
        shelves = new PgShelves(db.ds, "test", TypeExpander.NONE);
        a1 = w.published(A, 1, "{\"t\":\"policy\"}");
        a2 = w.published(A, 2, "{\"t\":\"memo\"}");          // A: readers see @2, a memo
        b1 = w.published(B, 1, "{\"t\":\"policy\"}");
        c1 = w.published(C, 1, "{\"t\":\"memo\"}");
        c2 = w.published(C, 2, "{\"t\":\"memo\"}");
        c3 = w.card(C, 3, "{\"t\":\"policy\"}", null, false);
        w.event(c3, "QUARANTINED");                                    // C: a held @3 that matches; readers stay on @2
        s1 = w.published(S1, 1, "{\"t\":\"policy\"}");
        p1 = w.published(P1, 1, "{\"t\":\"policy\"}");
        com.ash.suci.persistence.PgDirectory dir = new com.ash.suci.persistence.PgDirectory(db.ds);
        dir.add(HELD, com.ash.suci.core.directory.NodeType.STACK, "Held");
        dir.add(D, com.ash.suci.core.directory.NodeType.VOLUME, "Doc D");
        d1 = w.published(D, 1, "{\"t\":\"plain\"}");
        d2 = w.card(D, 2, "{\"t\":\"special\"}", null, false);
        w.event(d2, "QUARANTINED");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static UUID shelf(Viewer v, String kind, CallNumber home, String mode, String rule) {
        return shelves.create(v, new PgShelves.Draft(kind, home, "S " + UUID.randomUUID(), null, mode, rule, null)).id();
    }

    static List<String> names(Viewer v, UUID id) {
        return shelves.members(v, id, null, null, null, 200).members().stream().map(m -> m.callNumber() + "@" + m.editionNo() + ":" + m.via()).toList();
    }

    static ShelfException refused(Runnable r) {
        return assertThrows(ShelfException.class, r::run);
    }

    /** Matches every card whose t is policy, as the backfill would, and switches the version on. */
    static void backfill(UUID id) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            int version;
            String rule;
            try (var ps = c.prepareStatement("SELECT version, rule::text FROM shelf_versions WHERE shelf_id = ? AND state = 'PENDING' AND tx_to IS NULL")) {
                ps.setObject(1, id);
                try (var rs = ps.executeQuery()) {
                    rs.next();
                    version = rs.getInt(1);
                    rule = rs.getString(2);
                }
            }
            RuleSql.Compiled k = RuleSql.compile(ShelfRule.parse(rule), TypeExpander.NONE, List.of());
            List<UUID> hits = new ArrayList<>();
            try (var ps = c.prepareStatement("SELECT cc.card_id FROM catalog_cards cc WHERE " + k.sql("cc"))) {
                k.bind(ps, 1);
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        hits.add(rs.getObject(1, UUID.class));
                    }
                }
            }
            for (UUID h : hits) {
                ShelfMatches.record(c, id, version, h);
            }
            assertTrue(ShelfVersions.activate(c, id, version));
            c.commit();
        }
    }

    static final String POLICY = "{\"and\":[{\"under\":[\"ou=Risk,o=Bank\"]},{\"meta\":{\"source\":\"collected\",\"key\":\"t\",\"op\":\"eq\",\"value\":\"policy\"}}]}";

    @Test
    void staticMembersAreCutToTheReadersScope() throws SQLException {
        // a superuser-made Shelf naming Credit and Secret: Rita (no Secret) never sees S1, and never learns it is there
        Viewer root = Viewer.person("cara", NodeScope.ALL, NodeScope.ALL, false, ShelfWorld.all());
        UUID id = shelf(root, "SHELF", RISK, "STATIC", null);
        shelves.addMembers(root, id, List.of(new PgShelves.MemberSpec(CREDIT, "INCLUDE", null), new PgShelves.MemberSpec(S1, "INCLUDE", null)));
        assertEquals(List.of("cn=A,ou=Credit,ou=Risk,o=Bank@2:STATIC", "cn=B,ou=Credit,ou=Risk,o=Bank@1:STATIC", "cn=C,ou=Credit,ou=Risk,o=Bank@2:STATIC"),
                names(rita(), id));
        assertEquals(4, names(cara(), id).size());
        PgShelves.ShelfView seen = shelves.get(rita(), id);
        assertNull(seen.rule());
        assertNull(seen.nodes(), "only editors see the node list");
        assertFalse(seen.editable());
        assertEquals(2, shelves.get(cara(), id).nodes().size());
        // pages of one: a cursor, never a total
        PgShelves.MemberPage p = shelves.members(rita(), id, null, null, null, 1);
        assertEquals(1, p.members().size());
        assertNotNull(p.cursor());
        PgShelves.MemberPage q = shelves.members(rita(), id, null, null, p.cursor(), 2);
        assertEquals(List.of("cn=B,ou=Credit,ou=Risk,o=Bank", "cn=C,ou=Credit,ou=Risk,o=Bank"), q.members().stream().map(PgShelves.Member::callNumber).toList());
        assertNull(q.cursor());
        // Olga reads Ops only: the Risk Shelf does not exist for her
        assertEquals("There is no shelf " + id + ".", refused(() -> shelves.members(olga(), id, null, null, null, 10)).getMessage());
    }

    @Test
    void theOne404() {
        UUID hidden = shelf(cara(), "SHELF", RISK, "STATIC", null);
        UUID missing = UUID.randomUUID();
        ShelfException h = refused(() -> shelves.get(olga(), hidden)), m = refused(() -> shelves.get(olga(), missing));
        assertEquals(ShelfException.Kind.NOT_FOUND, h.kind());
        assertEquals(h.kind(), m.kind());
        assertEquals(h.getMessage().replace(hidden.toString(), "X"), m.getMessage().replace(missing.toString(), "X"));
        ShelfException add = refused(() -> shelves.addMembers(olga(), hidden, List.of(new PgShelves.MemberSpec(A, null, null))));
        assertEquals(h.getMessage(), add.getMessage(), "adding to a hidden shelf is the same 404");
        // a node the caller cannot read and a node that does not exist
        UUID mine = shelf(cara(), "SHELF", RISK, "STATIC", null);
        Viewer narrow = Viewer.person("cara", NodeScope.of(List.of(RISK), List.of(SECRET)), NodeScope.of(List.of(RISK), List.of()), false, ShelfWorld.all());
        ShelfException unreadable = refused(() -> shelves.addMembers(narrow, mine, List.of(new PgShelves.MemberSpec(S1, null, null))));
        CallNumber ghost = SECRET.child("cn", "Ghost");
        ShelfException absent = refused(() -> shelves.addMembers(cara(), mine, List.of(new PgShelves.MemberSpec(ghost, null, null))));
        assertEquals(unreadable.kind(), absent.kind());
        assertEquals(unreadable.getMessage().replace(S1.toString(), "X"), absent.getMessage().replace(ghost.toString(), "X"));
        // a rule naming a node the author cannot read: the same 404 as a missing node
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.create(narrow, new PgShelves.Draft("SHELF", RISK, "x", null, "DYNAMIC",
                "{\"under\":[\"ou=Secret,ou=Risk,o=Bank\"]}", null))).kind());
    }

    @Test
    void dynamicMembershipIsDecidedByTheEditionTheReaderSees() throws SQLException {
        UUID id = shelf(cara(), "SHELF", RISK, "DYNAMIC", POLICY);
        PgShelves.ShelfView v = shelves.get(cara(), id);
        assertEquals("PENDING", v.state());
        assertEquals(List.of(), names(cara(), id), "nothing before the backfill switches the version on");
        assertTrue(v.rule().contains("\"ou=Risk,o=Bank\""), "an editor reads the rule by Call Number");
        backfill(id);
        assertEquals("ACTIVE", shelves.get(cara(), id).state());
        // A@1 matched but readers see A@2 (a memo); C@3 matches but is held, readers see C@2; S1 matches but is outside Risk minus Secret for Rita
        assertEquals(List.of("cn=B,ou=Credit,ou=Risk,o=Bank@1:RULE"), names(rita(), id));
        assertEquals(List.of("cn=B,ou=Credit,ou=Risk,o=Bank@1:RULE", "cn=S1,ou=Secret,ou=Risk,o=Bank@1:RULE"), names(cara(), id));
        assertNull(shelves.get(rita(), id).rule(), "viewers never see the rule");
        // as known before the shelf was made: it did not exist
        Instant before = Instant.now().minusSeconds(3600);
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.members(rita(), id, null, before, null, 10)).kind());
    }

    @Test
    void aReleaseBringsAMatchingEditionInAndAShredTakesItOut() throws SQLException {
        UUID id = shelf(cara(), "SHELF", RISK, "DYNAMIC", POLICY.replace("\"policy\"", "\"special\""));
        backfill(id);
        assertEquals(List.of(), names(rita(), id), "D@2 matches but is held: readers see D@1");
        w.event(d2, "RELEASED");
        assertEquals(List.of("cn=D,ou=Held,ou=Risk,o=Bank@2:RULE"), names(rita(), id));
        try (Connection c = db.ds.getConnection()) {
            ShelfMatches.forget(c, d2);
        }
        assertEquals(List.of(), names(rita(), id));
        assertEquals(0, w.count("SELECT count(*) FROM shelf_volume_index WHERE shelf_id = '" + id + "'"));
    }

    @Test
    void aRuleChangeKeepsTheOldRuleUntilItsBackfillSwitches() throws SQLException {
        UUID id = shelf(cara(), "SHELF", RISK, "DYNAMIC", POLICY);
        backfill(id);
        String memo = POLICY.replace("\"policy\"", "\"memo\"");
        shelves.changeRule(cara(), id, "DYNAMIC", memo, null);
        assertEquals("PENDING", shelves.get(cara(), id).state());
        assertEquals(List.of("cn=B,ou=Credit,ou=Risk,o=Bank@1:RULE", "cn=S1,ou=Secret,ou=Risk,o=Bank@1:RULE"), names(cara(), id), "the old rule");
        String again = POLICY.replace("\"policy\"", "\"none\"");
        shelves.changeRule(cara(), id, "DYNAMIC", again, null);                  // changed again mid-backfill: the first PENDING is abandoned
        assertEquals(1, w.count("SELECT count(*) FROM shelf_backfills WHERE shelf_id = '" + id + "' AND state = 'ABANDONED'"));
        backfill(id);
        assertEquals(List.of(), names(cara(), id));
        assertEquals(1, w.count("SELECT count(*) FROM shelf_versions WHERE shelf_id = '" + id + "' AND tx_to IS NULL AND state IN ('ACTIVE','PENDING')"));
        assertThrows(ShelfException.class, () -> shelves.changeRule(rita(), id, "DYNAMIC", memo, null));
        assertEquals(ShelfException.Kind.CONFLICT, refused(() -> shelves.changeRule(cara(), id, "DYNAMIC", memo, "\"stale\"")).kind());
    }

    @Test
    void hybridExcludeBeatsTheRuleAndTheIncludes() throws SQLException {
        UUID id = shelf(cara(), "SHELF", RISK, "HYBRID", POLICY);
        backfill(id);
        shelves.addMembers(cara(), id, List.of(new PgShelves.MemberSpec(A, "INCLUDE", null), new PgShelves.MemberSpec(B, "EXCLUDE", null)));
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.addMembers(cara(), id, List.of(new PgShelves.MemberSpec(P1, null, null)))).kind(),
                "Cara cannot read Ops");
        assertEquals(List.of("cn=A,ou=Credit,ou=Risk,o=Bank@2:STATIC", "cn=S1,ou=Secret,ou=Risk,o=Bank@1:RULE"), names(cara(), id));
        shelves.removeMember(cara(), id, B, "EXCLUDE");
        assertTrue(names(cara(), id).contains("cn=B,ou=Credit,ou=Risk,o=Bank@1:RULE"));
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.removeMember(cara(), id, B, "EXCLUDE")).kind());
    }

    @Test
    void aPinShowsOnlyToReadersWhoMayReadThatEdition() {
        UUID id = shelf(cara(), "SHELF", RISK, "STATIC", null);
        shelves.addMembers(cara(), id, List.of(new PgShelves.MemberSpec(A, "INCLUDE", 1), new PgShelves.MemberSpec(B, "INCLUDE", 1)));
        // A@1 is superseded: Rita (no history) does not get it; Cara (curates, reads history) gets the pinned @1; B@1 is current for both
        assertEquals(List.of("cn=B,ou=Credit,ou=Risk,o=Bank@1:PIN"), names(rita(), id));
        assertEquals(List.of("cn=A,ou=Credit,ou=Risk,o=Bank@1:PIN", "cn=B,ou=Credit,ou=Risk,o=Bank@1:PIN"), names(cara(), id));
        // Rita cannot pin what she cannot read: the held C@3
        UUID st = shelves.create(rita(), new PgShelves.Draft("STUDY_TABLE", null, "mine", null, null, null, null)).id();
        assertEquals("There is no Edition 3 of " + C + ".", refused(() -> shelves.addMembers(rita(), st, List.of(new PgShelves.MemberSpec(C, null, 3)))).getMessage());
        shelves.addMembers(rita(), st, List.of(new PgShelves.MemberSpec(C, null, 2)));
    }

    @Test
    void studyTablesAndAgents() throws SQLException {
        assertEquals(ShelfException.Kind.INVALID, refused(() -> shelves.create(rita(), new PgShelves.Draft("STUDY_TABLE", null, "x", null, null, null, 91))).kind());
        assertEquals(ShelfException.Kind.INVALID, refused(() -> shelves.create(rita(), new PgShelves.Draft("STUDY_TABLE", null, "x", null, "DYNAMIC", POLICY, null))).kind());
        assertEquals(ShelfException.Kind.INVALID, refused(() -> shelves.create(rita(), new PgShelves.Draft("READING_ROOM", RISK, "x", null, null, null, null))).kind());
        PgShelves.ShelfView t = shelves.create(rita(), new PgShelves.Draft("STUDY_TABLE", RISK, "reading", null, null, null, null));
        assertTrue(t.expiresAt().isAfter(Instant.now().plusSeconds(29L * 86400)) && t.expiresAt().isBefore(Instant.now().plusSeconds(31L * 86400)), "30 days");
        assertEquals(1, w.count("SELECT count(*) FROM work_queue WHERE kind = 'shelf.expire' AND partition_key = '" + t.id() + "'"));
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.get(cara(), t.id())).kind(), "a Study Table is its owner's and its shares'");
        // the agent: its own Study Table, filled, seen by its sponsor; no rule, no Shelf, no share
        PgShelves.ShelfView mine = shelves.create(bot(), new PgShelves.Draft("STUDY_TABLE", null, "bot's", null, null, null, 7));
        shelves.addMembers(bot(), mine.id(), List.of(new PgShelves.MemberSpec(A, null, null)));
        assertEquals(List.of("cn=A,ou=Credit,ou=Risk,o=Bank@2:STATIC"), names(bot(), mine.id()));
        assertEquals(List.of("cn=A,ou=Credit,ou=Risk,o=Bank@2:STATIC"), names(rita(), mine.id()), "its sponsor sees it");
        assertEquals(ShelfException.Kind.FORBIDDEN, refused(() -> shelves.create(bot(), new PgShelves.Draft("SHELF", RISK, "x", null, null, null, null))).kind());
        assertEquals(ShelfException.Kind.FORBIDDEN, refused(() -> shelves.preview(bot(), POLICY, 10)).kind());
        assertEquals(ShelfException.Kind.FORBIDDEN, refused(() -> shelves.share(bot(), mine.id(), new PgShelves.Grantee("cara", "USER", NodeScope.ALL), "VIEW")).kind());
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.addMembers(bot(), t.id(), List.of(new PgShelves.MemberSpec(A, null, null)))).kind(),
                "its sponsor's Study Table is not the agent's: it does not see it");
        // an agent whose person cannot see a Study Table does not see it either
        Viewer stray = new Viewer("bot", true, List.of("olga"), NodeScope.of(List.of(RISK), List.of()), NodeScope.NONE, false, ShelfWorld.all());
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.get(stray, t.id())).kind());
    }

    @Test
    void anExpiredStudyTableIsGoneButItsOwnerKeepsTheAsOfView() throws Exception {
        PgShelves.ShelfView t = shelves.create(rita(), new PgShelves.Draft("STUDY_TABLE", RISK, "short", null, null, null, 1));
        shelves.addMembers(rita(), t.id(), List.of(new PgShelves.MemberSpec(B, null, null)));
        assertTrue(shelves.share(rita(), t.id(), new PgShelves.Grantee("cara", "USER", cara().read()), "VIEW").direct());
        assertEquals(1, names(cara(), t.id()).size(), "shared directly: Cara reads the home Wing");
        assertEquals(ShelfException.Kind.INVALID, refused(() -> shelves.update(rita(), t.id(), null, null, Instant.now().plusSeconds(91L * 86400), null)).kind());
        shelves.update(rita(), t.id(), null, null, Instant.now().plusMillis(1500), null);
        Thread.sleep(800);
        Instant open = Instant.now();
        Thread.sleep(1200);
        assertFalse(shelves.expire(UUID.randomUUID()));
        assertTrue(shelves.expire(t.id()));
        assertFalse(shelves.expire(t.id()), "once");
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.get(rita(), t.id())).kind());
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.members(cara(), t.id(), open, open, null, 10)).kind(), "a share ends at expiry");
        assertEquals(List.of("cn=B,ou=Credit,ou=Risk,o=Bank@1"), shelves.members(rita(), t.id(), open, open, null, 10).members().stream()
                .map(m -> m.callNumber() + "@" + m.editionNo()).toList(), "the owner keeps the as-of view");
        assertEquals(0, w.count("SELECT count(*) FROM shelf_shares WHERE shelf_id = '" + t.id() + "' AND tx_to IS NULL"));
        assertEquals(1, w.count("SELECT count(*) FROM shelves WHERE shelf_id = '" + t.id() + "'"), "nothing is deleted");
    }

    @Test
    void sharesWidenOnlyThroughApprovalExceptAnOwnersDirectViewShare() throws SQLException {
        PgShelves.ShelfView t = shelves.create(rita(), new PgShelves.Draft("STUDY_TABLE", RISK, "shared", null, null, null, null));
        assertEquals("An EDIT share needs approval.", shelves.share(rita(), t.id(), new PgShelves.Grantee("cara", "USER", cara().read()), "EDIT").reason());
        assertEquals("A share to a group or an agent needs approval.", shelves.share(rita(), t.id(), new PgShelves.Grantee("team", "GROUP", cara().read()), "VIEW").reason());
        assertFalse(shelves.share(rita(), t.id(), new PgShelves.Grantee("olga", "USER", olga().read()), "VIEW").direct(), "Olga cannot read the home");
        assertEquals(0, w.count("SELECT count(*) FROM shelf_shares WHERE shelf_id = '" + t.id() + "'"), "nothing written before approval");
        shelves.addMembers(rita(), t.id(), List.of(new PgShelves.MemberSpec(A, null, null)));
        try (Connection c = db.ds.getConnection()) {
            assertThrows(IllegalStateException.class, () -> shelves.applyShare(c, t.id(), new PgShelves.Grantee("olga", "USER", olga().read()), "EDIT", "rita", null),
                    "an EDIT grantee must see every node the shelf names");
            shelves.applyShare(c, t.id(), new PgShelves.Grantee("olga", "USER", olga().read()), "VIEW", "rita", null);
        }
        assertEquals(List.of(), names(olga(), t.id()), "a selector, never a grant: Olga sees the shelf, and none of what she cannot read");
        shelves.revoke(rita(), t.id(), "olga");
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.get(olga(), t.id())).kind());
    }

    @Test
    void aRuleOverANodeTheAuthorCannotReadIsTheSame404() {
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.preview(rita(), POLICY.replace("ou=Risk,o=Bank", "o=Bank"), 50)).kind());
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.validateRule(rita(), POLICY.replace("ou=Risk,o=Bank", "ou=Secret,ou=Risk,o=Bank"))).kind());
        assertTrue(shelves.validateRule(rita(), POLICY).contains("ou=Risk,o=Bank"));
    }

    @Test
    void previewUnderARootTheAuthorReads() {
        List<String> seen = shelves.preview(rita(), POLICY, 50).stream().map(PgShelves.Member::callNumber).toList();
        assertTrue(seen.contains(B.toString()));
        assertFalse(seen.contains(S1.toString()), "never what the author cannot read");
        assertFalse(seen.contains(A.toString()), "the Edition the author sees decides");
        UUID id = shelf(cara(), "SHELF", RISK, "STATIC", null);
        Supplier<List<UUID>> listed = () -> shelves.list(rita(), "SHELF", null, null, 200).shelves().stream().map(PgShelves.ShelfView::id).toList();
        assertTrue(listed.get().contains(id));
        assertFalse(shelves.list(olga(), null, null, null, 200).shelves().stream().anyMatch(s -> s.id().equals(id)));
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.list(rita(), null, SECRET, null, 10)).kind());
    }

    /** Counts the statements prepared on its connections: the steps a call takes, without timing it. */
    static final class Counting {
        final java.util.concurrent.atomic.AtomicInteger statements = new java.util.concurrent.atomic.AtomicInteger();

        javax.sql.DataSource wrap(javax.sql.DataSource ds) {
            ClassLoader loader = PgShelvesTest.class.getClassLoader();
            return (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[] {javax.sql.DataSource.class}, (p, m, a) -> {
                Object out = call(m, ds, a);
                if (!m.getName().equals("getConnection")) {
                    return out;
                }
                Connection c = (Connection) out;
                return java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[] {Connection.class}, (p2, m2, a2) -> {
                    if (m2.getName().equals("prepareStatement")) {
                        statements.incrementAndGet();
                    }
                    return call(m2, c, a2);
                });
            });
        }

        static Object call(java.lang.reflect.Method m, Object target, Object[] args) throws Throwable {
            try {
                return m.invoke(target, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        }

        int steps(Runnable r) {
            int before = statements.get();
            assertThrows(ShelfException.class, r::run);
            return statements.get() - before;
        }
    }

    @Test
    void aMissingIdTakesTheStepsOfAHiddenOneOnMembersAndResolve() {
        UUID hidden = shelf(cara(), "SHELF", RISK, "STATIC", null), missing = UUID.randomUUID();
        Counting n = new Counting();
        PgShelves counted = new PgShelves(n.wrap(db.ds), "test", TypeExpander.NONE);
        Instant now = Instant.now();
        assertEquals(n.steps(() -> counted.members(olga(), hidden, null, null, null, 10)), n.steps(() -> counted.members(olga(), missing, null, null, null, 10)),
                "members: the same reads for a hidden Shelf and a missing one");
        assertEquals(n.steps(() -> counted.resolve(olga(), hidden, now, now)), n.steps(() -> counted.resolve(olga(), missing, now, now)),
                "resolve (Tier C, facts, graph and search shelf=): the same reads");
        assertEquals(n.steps(() -> counted.get(olga(), hidden)), n.steps(() -> counted.get(olga(), missing)), "get, as before");
        assertEquals(refused(() -> shelves.resolve(olga(), hidden, now, now)).getMessage().replace(hidden.toString(), "X"),
                refused(() -> shelves.resolve(olga(), missing, now, now)).getMessage().replace(missing.toString(), "X"));
        // a retired Shelf the reader may not see: "was once a Shelf" takes the steps of "never was"
        UUID retired = shelf(cara(), "SHELF", RISK, "STATIC", null);
        shelves.retire(cara(), retired);
        assertEquals(n.steps(() -> counted.members(olga(), retired, null, null, null, 10)), n.steps(() -> counted.members(olga(), missing, null, null, null, 10)),
                "members: the same reads for a retired hidden Shelf and a missing one");
        assertEquals(n.steps(() -> counted.resolve(olga(), retired, now, now)), n.steps(() -> counted.resolve(olga(), missing, now, now)),
                "resolve: the same reads for a retired hidden Shelf");
        assertEquals(n.steps(() -> counted.get(olga(), retired)), n.steps(() -> counted.get(olga(), missing)), "get: the same reads for a retired hidden Shelf");
    }

    @Test
    void aPastValidAtAnswersOnAShelfMadeNowAndAPastKnownAtDoesNot() throws SQLException {
        UUID id = shelf(cara(), "SHELF", RISK, "STATIC", null);
        shelves.addMembers(cara(), id, List.of(new PgShelves.MemberSpec(B, "INCLUDE", null)));
        assertEquals(1, w.count("SELECT count(*) FROM shelf_versions WHERE shelf_id = '" + id + "' AND valid_from = '-infinity'"), "transaction time only");
        assertEquals(1, w.count("SELECT count(*) FROM shelf_members WHERE shelf_id = '" + id + "' AND valid_from = '-infinity'"));
        Instant past = Instant.now().minusSeconds(86_400), now = Instant.now();
        assertNotNull(shelves.members(rita(), id, past, now, null, 10), "a past valid time, known now: the Shelf answers");
        assertEquals(id, shelves.resolve(rita(), id, past, now).shelfId());
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.members(rita(), id, now, past, null, 10)).kind(), "as known before it was made");
        assertEquals(ShelfException.Kind.NOT_FOUND, refused(() -> shelves.resolve(rita(), id, now, past)).kind());
    }

    @Test
    void aShareLeftForApprovalIsAuditedAsAProposal() throws SQLException {
        PgShelves.ShelfView t = shelves.create(rita(), new PgShelves.Draft("STUDY_TABLE", RISK, "proposed", null, null, null, null));
        assertFalse(shelves.share(rita(), t.id(), new PgShelves.Grantee("cara", "USER", cara().read()), "EDIT").direct());
        String target = "' AND target = '" + t.id() + "'";
        assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.share.propose' AND outcome = 'ALLOWED" + target));
        assertEquals(0, w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.share" + target), "nothing was shared");
        assertTrue(shelves.share(rita(), t.id(), new PgShelves.Grantee("cara", "USER", cara().read()), "VIEW").direct());
        assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.share' AND outcome = 'ALLOWED" + target));
    }

    @Test
    void aSchemaRefusalWithNoSentenceIsStillOneSentence() {
        RuntimeException e = PgShelves.translate(new SQLException("ERROR: suci: ", "23514"));
        assertEquals("The shelf breaks a rule of the schema.", e.getMessage());
        assertEquals("A Shelf's home is a Library or a Wing.",
                PgShelves.translate(new SQLException("ERROR: suci: a Shelf's home is a Library or a Wing\n  Where: PL/pgSQL", "23514")).getMessage());
    }

    @Test
    void aFailureAfterTheCommitWritesNoSecondAuditLine() throws SQLException {
        String target = "t-" + UUID.randomUUID();
        assertThrows(IllegalStateException.class, () -> shelves.<String, String>write(cara(), "shelf.test", target, c -> target, (c, done) -> {
            throw new IllegalStateException("the answer could not be built");
        }));
        assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.test' AND target = '" + target + "'"), "the change happened: one line");
        assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.test' AND target = '" + target + "' AND outcome = 'ALLOWED'"));
    }

    @Test
    void everyCallIsAudited() throws SQLException {
        UUID id = shelf(cara(), "SHELF", RISK, "STATIC", null);
        refused(() -> shelves.get(olga(), id));
        refused(() -> shelves.create(cara(), new PgShelves.Draft("SHELF", RISK, "", null, null, null, null)));
        assertTrue(w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.create' AND outcome = 'ALLOWED' AND target = '" + id + "'") == 1);
        assertTrue(w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.read' AND outcome = 'DENIED' AND principal_id = 'olga' AND target = '" + id + "'") == 1);
        assertTrue(w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.create' AND outcome = 'FAILED'") >= 1);
        assertEquals(0, w.count("SELECT count(*) FROM audit_log WHERE outcome NOT IN ('ALLOWED','DENIED','FAILED')"));
    }
}
