// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The R1 gate's "as-of replay of ACLs is correct": a random history of grants, DENYs, roles, nested group memberships, their ends and
 * their corrections (back-dated and future-dated), checked at hundreds of (business date, known at) points against a model that knows
 * nothing of SQL: it replays only the changes recorded by the "known at" moment and evaluates them at the business date.
 */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class AsOfReplayTest {

    static TestDatabase db;
    static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    static final List<CallNumber> NODES = new ArrayList<>();
    static final List<String> PEOPLE = List.of("u0", "u1", "u2", "u3", "u4", "g-desk", "g-team");
    static final List<String> USERS = List.of("u0", "u1", "u2", "u3", "u4");
    static final Map<String, Set<Permission>> ROLES = Map.of("reader", Set.of(Permission.READ), "writer", Set.of(Permission.READ, Permission.WRITE),
            "curator", Set.of(Permission.READ, Permission.WRITE, Permission.CURATE));

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        String[][] tree = {{"o=R", "LIBRARY"}, {"ou=A,o=R", "WING"}, {"ou=B,o=R", "WING"}, {"ou=A1,ou=A,o=R", "STACK"}, {"ou=A2,ou=A,o=R", "STACK"},
                {"ou=B1,ou=B,o=R", "STACK"}, {"cn=V1,ou=A1,ou=A,o=R", "VOLUME"}, {"cn=V2,ou=A1,ou=A,o=R", "VOLUME"}, {"cn=V3,ou=A2,ou=A,o=R", "VOLUME"},
                {"cn=V4,ou=B1,ou=B,o=R", "VOLUME"}};
        for (String[] n : tree) {
            CallNumber cn = CallNumber.parse(n[0]);
            dir.add(cn, NodeType.valueOf(n[1]), n[0]);
            NODES.add(cn);
        }
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------ the model

    /** One fact as the model holds it: who, what, where, and the business interval [from, to). */
    static final class Fact {
        final String kind;           // ROLE, ACL, MEMBER
        final String who, what;      // principal; role id, "ALLOW:READ"..., or the group
        final CallNumber at;
        final Instant from;
        Instant to;
        UUID id;

        Fact(String kind, String who, String what, CallNumber at, Instant from) {
            this.kind = kind;
            this.who = who;
            this.what = what;
            this.at = at;
            this.from = from;
        }

        boolean validAt(Instant t) {
            return !from.isAfter(t) && (to == null || to.isAfter(t));
        }

        Fact copy() {
            Fact f = new Fact(kind, who, what, at, from);
            f.to = to;
            f.id = id;
            return f;
        }
    }

    /** The model's answer: may {@code p} use {@code perm} on {@code node} on business date {@code t}, given these facts. */
    static boolean model(List<Fact> facts, String p, Permission perm, CallNumber node, Instant t) {
        Set<String> ids = new LinkedHashSet<>(List.of(p));
        for (int depth = 0; depth < 16; depth++) {                       // nested groups, as access control follows them
            boolean grew = false;
            for (Fact f : facts) {
                if (f.kind.equals("MEMBER") && f.validAt(t) && ids.contains(f.who)) {
                    grew |= ids.add(f.what);
                }
            }
            if (!grew) {
                break;
            }
        }
        boolean allowed = false, denied = false;
        for (Fact f : facts) {
            if (!ids.contains(f.who) || !f.validAt(t) || f.at == null || !f.at.contains(node)) {
                continue;
            }
            if (f.kind.equals("ROLE")) {
                allowed |= ROLES.get(f.what).contains(perm);
            } else if (f.kind.equals("ACL")) {
                Permission line = Permission.valueOf(f.what.substring(f.what.indexOf(':') + 1));
                if (f.what.startsWith("ALLOW")) {
                    allowed |= line.includes(perm);
                } else {
                    denied |= perm.includes(line);                       // DENY READ refuses WRITE too; DENY WRITE leaves READ
                }
            }
        }
        return allowed && !denied;
    }

    // ------------------------------------------------------------------------------------------------------------------------- the test

    @Test
    void everyAsOfAnswerMatchesAReplayOfWhatWasKnownThen() throws Exception {
        long seed = Long.getLong("suci.replay.seed", System.nanoTime());
        Random r = new Random(seed);
        PgAccessControl ac = new PgAccessControl(db.ds);
        for (String p : PEOPLE) {
            ac.addPrincipal(p, p.startsWith("g-") ? PrincipalKind.GROUP : PrincipalKind.USER, p);
        }
        List<Fact> facts = new ArrayList<>();
        List<List<Fact>> known = new ArrayList<>();                        // the facts as they stood after each change
        List<Instant> knownAt = new ArrayList<>();                         // the database clock just after each change
        Set<Instant> boundaries = new TreeSet<>();
        knownAt.add(clock());
        known.add(List.of());
        int changes = 0;
        for (int i = 0; i < 140; i++) {
            Instant t = T0.plus(Duration.ofHours(r.nextInt(24 * 120)));
            int kind = r.nextInt(10);
            Fact open = pickOpen(facts, r);
            if (kind < 3) {                                              // a role, at any node (people and groups)
                String p = PEOPLE.get(r.nextInt(PEOPLE.size()));
                String role = List.copyOf(ROLES.keySet()).get(r.nextInt(ROLES.size()));
                CallNumber at = NODES.get(r.nextInt(NODES.size()));
                Fact f = new Fact("ROLE", p, role, at, t);
                f.id = ac.assignRole(p, role, at, t, "setup").id();
                facts.add(f);
            } else if (kind < 5) {                                       // an ACL line: ALLOW or DENY of READ or WRITE, maybe already bounded
                String p = PEOPLE.get(r.nextInt(PEOPLE.size()));
                Effect e = r.nextInt(3) == 0 ? Effect.DENY : Effect.ALLOW;
                Permission perm = r.nextBoolean() ? Permission.READ : Permission.WRITE;
                CallNumber at = NODES.get(r.nextInt(NODES.size()));
                Fact f = new Fact("ACL", p, e + ":" + perm, at, t);
                f.to = r.nextInt(4) == 0 ? t.plus(Duration.ofDays(1 + r.nextInt(30))) : null;
                f.id = ac.grant(new AclEntry(null, at, p, perm, e, t, f.to, "setup", "replay")).id();
                facts.add(f);
            } else if (kind < 7) {                                       // a membership: a user in a group, or the desk inside the team
                String g = r.nextInt(4) == 0 ? "g-team" : "g-desk";
                String m = g.equals("g-team") && r.nextBoolean() ? "g-desk" : USERS.get(r.nextInt(USERS.size()));
                if (facts.stream().anyMatch(f -> f.kind.equals("MEMBER") && f.who.equals(m) && f.what.equals(g))) {
                    continue;                                            // one membership record per pair in this test
                }
                ac.addMember(g, m, t);
                facts.add(new Fact("MEMBER", m, g, null, t));
            } else if (open != null) {                                   // an end: back-dated or future-dated, a correction of what was known
                long span = Duration.between(open.from, open.to == null ? open.from.plus(Duration.ofDays(150)) : open.to).toHours();
                if (span < 2) {
                    continue;
                }
                Instant end = open.from.plus(Duration.ofHours(1 + r.nextInt((int) span - 1)));
                switch (open.kind) {
                    case "ROLE" -> ac.endRole(open.id, end, "setup");
                    case "ACL" -> ac.endGrant(open.id, end, "setup", "replay");
                    default -> ac.endMembership(open.what, open.who, end);
                }
                if (open.kind.equals("ACL") || open.kind.equals("ROLE")) {
                    // an end writes a new version of the record: the id the model holds must follow it
                    open.id = latestId(open.kind, open.id);
                }
                Fact closed = open.copy();
                closed.to = end;
                facts.set(facts.indexOf(open), closed);
            } else {
                continue;
            }
            changes++;
            for (Fact f : facts) {
                boundaries.add(f.from);
                if (f.to != null) {
                    boundaries.add(f.to);
                }
            }
            known.add(facts.stream().map(Fact::copy).toList());
            knownAt.add(clock());
        }

        // the questions: business dates at every boundary, just before it, and at random; known at every recorded moment and between
        List<Instant> dates = new ArrayList<>();
        for (Instant b : boundaries) {
            dates.add(b);
            dates.add(b.minusMillis(1));
        }
        for (int i = 0; i < 20; i++) {
            dates.add(T0.minus(Duration.ofDays(10)).plus(Duration.ofHours(r.nextInt(24 * 300))));
        }
        int asked = 0, wrong = 0, yes = 0, corrected = 0;
        List<Fact> latest = known.getLast();
        List<String> failures = new ArrayList<>();
        for (int k = 0; k < knownAt.size(); k += Math.max(1, knownAt.size() / 30)) {
            List<Fact> then = known.get(k);
            for (int d = 0; d < 12; d++) {
                Instant date = dates.get(r.nextInt(dates.size()));
                AsOf asOf = new AsOf(date, knownAt.get(k));
                for (String p : PEOPLE) {
                    for (Permission perm : List.of(Permission.READ, Permission.WRITE)) {
                        var scope = ac.scope(p, perm, asOf);
                        for (CallNumber node : NODES) {
                            boolean expected = model(then, p, perm, node, date);
                            asked++;
                            yes += expected ? 1 : 0;
                            corrected += expected != model(latest, p, perm, node, date) ? 1 : 0;   // what was known then differs from now
                            if (scope.covers(node) != expected) {
                                wrong++;
                                if (failures.size() < 10) {
                                    failures.add("scope " + p + " " + perm + " " + node + " on " + date + " known at change " + k + ": engine "
                                            + scope.covers(node) + ", replay " + expected);
                                }
                            }
                        }
                    }
                    for (CallNumber node : NODES) {                      // the check by permission name, which content reads use
                        boolean expected = model(then, p, Permission.READ, node, date);
                        boolean engine = ac.permissionsAt(p, node, asOf).contains("content.read");
                        asked++;
                        if (engine != expected) {
                            wrong++;
                            if (failures.size() < 10) {
                                failures.add("permissionsAt " + p + " " + node + " on " + date + " known at change " + k + ": engine " + engine + ", replay " + expected);
                            }
                        }
                    }
                }
            }
        }
        System.out.printf("as-of replay: seed %d, %d changes, %d answers checked (%d yes; %d where what was known then differs from now), %d wrong%n",
                seed, changes, asked, yes, corrected, wrong);
        // the test has teeth: an engine that ignored "known at", or answered always yes or always no, would fail it
        assertTrue(corrected > asked / 50, "enough answers depend on when they were known: " + corrected);
        assertTrue(yes > asked / 20 && yes < asked - asked / 20, "a mix of yes and no: " + yes + " of " + asked);
        assertTrue(changes > 80, "the history is long enough to mean something: " + changes);
        assertEquals(0, wrong, "seed " + seed + " (rerun with -Dsuci.replay.seed=" + seed + "):\n" + String.join("\n", failures));
    }

    private static Fact pickOpen(List<Fact> facts, Random r) {
        // a role or ACL line can be ended (or ended earlier) while it is open at the new end; a membership only while it has none
        List<Fact> open = facts.stream().filter(f -> f.to == null || !f.kind.equals("MEMBER")).toList();
        return open.isEmpty() ? null : open.get(r.nextInt(open.size()));
    }

    /** The database's clock, a moment after the last change committed (and before the next begins). */
    private static Instant clock() throws Exception {
        Thread.sleep(2);
        try (var c = db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT clock_timestamp()")) {
            rs.next();
            Instant t = rs.getTimestamp(1).toInstant();
            Thread.sleep(2);
            return t;
        }
    }

    /** The id of the current version of a role assignment or ACL line, after an end wrote its successor. */
    private static UUID latestId(String kind, UUID old) throws SQLException {
        String sql = kind.equals("ROLE")
                ? "SELECT n.assignment_id FROM role_assignments o JOIN role_assignments n ON n.principal_id = o.principal_id AND n.role_id = o.role_id "
                        + "AND n.scope_path = o.scope_path AND n.valid_from = o.valid_from WHERE o.assignment_id = ? AND n.tx_to IS NULL"
                : "SELECT n.acl_event_id FROM library_acl_history o JOIN library_acl_history n ON n.node_id = o.node_id AND n.principal_id = o.principal_id "
                        + "AND n.permission = o.permission AND n.effect = o.effect AND n.valid_from = o.valid_from WHERE o.acl_event_id = ? AND n.tx_to IS NULL";
        try (var c = db.ds.getConnection(); var ps = c.prepareStatement(sql)) {
            ps.setObject(1, old);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? (UUID) rs.getObject(1) : old;
            }
        }
    }
}
