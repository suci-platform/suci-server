// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence.epoch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.RoleAssignment;
import com.ash.suci.core.epoch.EpochClock.Reading;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgStacks;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The Fable gate of the epoch caches (Sprint 10, §3): a cache never serves an answer that the database, read at that moment, would refuse,
 * across nodes and across a lost notification.
 *
 * <p>Two nodes share one database. Node A listens normally, and its listener connection is terminated from the server side every so often;
 * node B throws every notification away. A random sequence of access changes (grants and denials, ended at once or later, memberships,
 * roles, node moves, rows that start or end a moment later) and publication changes (publish, quarantine, release, shred, supersede, legal
 * holds, Editions and document windows that open or shut a moment later) runs; after each, both nodes answer from their caches and the
 * answer is compared with {@link com.ash.suci.persistence.PgAccessControl} at the same reading, and VisibleNow, whenever it says it is
 * usable, with {@code reader_edition} in the very statement that read the log head. A control with the per-request check switched off
 * (notifications alone) must find wrong answers, or the test would prove nothing.
 */
class EpochDifferentialTest {

    static final long SEED = Long.getLong("suci.epochs.seed", 20261219L);
    static final int STEPS = Integer.getInteger("suci.epochs.steps", 1_200);

    static EpochWorld world;
    static EpochWorld.Node a;
    static EpochWorld.Node b;
    static final List<String> PRINCIPALS = List.of("u0", "u1", "u2", "u3", "u4", "u5", "g0", "g1", "g2");
    static final List<String> USERS = List.of("u0", "u1", "u2", "u3", "u4", "u5");
    static final List<String> GROUPS = List.of("g0", "g1", "g2");

    final List<UUID> openLines = new ArrayList<>();
    final List<UUID> openAllows = new ArrayList<>();
    final List<String[]> memberships = new ArrayList<>();
    final List<UUID> openRoles = new ArrayList<>();
    final List<UUID> cards = new ArrayList<>();
    final List<UUID> quarantined = new ArrayList<>();
    static final Map<UUID, Integer> versions = new ConcurrentHashMap<>();
    int refused;

    @BeforeAll
    static void build() throws Exception {
        world = new EpochWorld();
        a = world.node("a", true);
        b = world.node("b", true);
        b.clock.dropNotifications(true);
        assertTrue(a.clock.awaitListening(10_000) && b.clock.awaitListening(10_000), "both listeners up");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (world != null) {
            world.close();
        }
    }

    // ------------------------------------------------------------------------------------------------------------- the differential run

    @Test
    void cachesAgreeWithTheDatabaseAcrossNodesLostNotificationsAndAKilledListener() throws Exception {
        Random rnd = new Random(SEED);
        long compared = 0, visUsable = 0, visUnusable = 0, staleIgnoringHead = 0, kills = 0;
        List<Long> lags = new ArrayList<>();
        List<String> wrong = new ArrayList<>();
        for (int step = 0; step < STEPS; step++) {
            boolean publication = rnd.nextInt(10) < 4;
            if (publication) {
                publicationChange(rnd);
            } else {
                accessChange(rnd);
            }
            if (rnd.nextInt(8) == 0) {
                Thread.sleep(rnd.nextInt(250));                       // let dated rows start and end on their own
            }
            if (step % 150 == 75) {
                kills += a.killListener();                            // node A answers while its listener is down and reconnecting
            }
            List<CallNumber> nodes = nodes();
            for (EpochWorld.Node n : List.of(a, b)) {
                compared += compareAccess(n, rnd, nodes, step, wrong);
                Visible v = visibleProbe(n);
                if (v.usable) {
                    visUsable++;
                    if (!v.same) {
                        wrong.add("step " + step + " node " + n.id + ": VisibleNow " + v.cached + " but the database " + v.sql);
                    }
                } else {
                    visUnusable++;
                    if (!v.same) {
                        staleIgnoringHead++;
                    }
                }
            }
            if (publication && step % 10 == 0) {
                lags.add(Math.max(lag(a), lag(b)));
            }
            assertTrue(wrong.isEmpty(), "answers the database refuses: " + wrong);
        }
        lags.sort(Long::compare);
        long[] ha = a.access.scopes.counts();
        long[] hb = b.access.scopes.counts();
        String summary = "epoch differential: seed " + SEED + ", " + STEPS + " changes, " + compared + " cached answers compared, " + refused
                + " changes refused by the store, " + kills + " listener kills; card scopes A hits/misses " + ha[0] + "/" + ha[1] + ", B " + hb[0] + "/"
                + hb[1] + "; VisibleNow usable " + visUsable + ", unusable " + visUnusable + " (" + staleIgnoringHead
                + " of which wrong had the head been ignored); catch-up lag p50 " + lags.get(lags.size() / 2) + " ms, max " + lags.getLast() + " ms";
        System.out.println(summary);
        assertTrue(ha[0] > 0 && hb[0] > 0, "the caches served hits: " + summary);
        assertTrue(visUsable > STEPS / 4, "VisibleNow is usable most of the time: " + summary);
        assertTrue(lags.getLast() < 5_000, "a change reaches VisibleNow within seconds: " + summary);
    }

    /** With the per-request reading ignored and notifications lost, the same comparison finds answers the database refuses. */
    @Test
    void theControlWithoutTheReadingFindsLeaks() throws Exception {
        EpochWorld.Node c = world.node("control", true);
        try {
            c.clock.dropNotifications(true);
            assertTrue(c.clock.awaitListening(10_000));
            for (EpochCache<?, ?> cache : List.of(c.access.scopes, c.access.permissions, c.access.roles, c.access.installation, c.access.boundaries)) {
                cache.controlSkipCheck(true);
            }
            Random rnd = new Random(SEED + 1);
            List<String> wrong = new ArrayList<>();
            for (int step = 0; step < 200 && wrong.isEmpty(); step++) {
                accessChange(rnd);
                compareAccess(c, rnd, nodes(), step, wrong);
            }
            System.out.println("epoch control: " + (wrong.isEmpty() ? "no leak found" : "first leak: " + wrong.getFirst()));
            assertTrue(!wrong.isEmpty(), "the control finds leaks, so the differential test can see them");
        } finally {
            c.close();
        }
    }

    /**
     * Narrowing only, while three probers ask both nodes: an answer given after a change's commit returned never includes what the change took
     * away (the probers take the latest finished change's truth, then ask the cache).
     */
    @Test
    void probesAfterANarrowingNeverSeeWhatItTookAway() throws Exception {
        Random rnd = new Random(SEED + 2);
        Thread.sleep(2_000);                                           // rows another test dated a moment ahead have started or ended
        List<CallNumber> nodes = nodes();
        for (String p : PRINCIPALS) {                                  // a wide start, so there is something to take away
            for (int i = 0; i < 3; i++) {
                grant(p, nodes.get(rnd.nextInt(nodes.size())), Effect.ALLOW, Instant.now(), null);
            }
        }
        for (String u : USERS) {
            tryRun(() -> openRoles.add(world.direct.assignRole(u, "reader", world.wings.get(rnd.nextInt(world.wings.size())), Instant.now(), "root").id()));
            tryRun(() -> addMember(GROUPS.get(rnd.nextInt(GROUPS.size())), u, Instant.now()));
        }
        Map<Integer, Map<String, Set<CallNumber>>> truths = new ConcurrentHashMap<>();
        AtomicInteger done = new AtomicInteger();
        truths.put(0, truth(nodes));
        AtomicBoolean stop = new AtomicBoolean();
        List<String> leaks = new CopyOnWriteArrayList<>();
        AtomicLong probes = new AtomicLong();
        List<Thread> probers = new ArrayList<>();
        for (EpochWorld.Node n : List.of(a, b, a)) {
            probers.add(Thread.ofPlatform().start(() -> {
                Random r = new Random();
                while (!stop.get()) {
                    int m = done.get();
                    Map<String, Set<CallNumber>> truth = truths.get(m);
                    String p = PRINCIPALS.get(r.nextInt(PRINCIPALS.size()));
                    CardScope s = n.access.scope(p, Permission.READ);
                    Set<CallNumber> seen = covered(s, nodes);
                    if (!truth.get(p).containsAll(seen)) {
                        leaks.add("node " + n.id + " after change " + m + ": " + p + " sees " + seen + ", the database " + truth.get(p));
                    }
                    probes.incrementAndGet();
                }
            }));
        }
        AtomicLong visibleChecked = new AtomicLong();
        for (EpochWorld.Node n : List.of(a, b)) {
            // VisibleNow's check is a snapshot and one statement, so it holds under any concurrent change, widening ones included
            probers.add(Thread.ofPlatform().start(() -> {
                while (!stop.get()) {
                    try {
                        Visible v = visibleProbe(n);
                        if (v.usable) {
                            visibleChecked.incrementAndGet();
                            if (!v.same) {
                                leaks.add("node " + n.id + ": VisibleNow " + v.cached + " but the database " + v.sql);
                            }
                        }
                    } catch (SQLException e) {
                        leaks.add("node " + n.id + ": " + e.getMessage());
                    }
                }
            }));
        }
        long until = System.currentTimeMillis() + 10_000;
        int changes = 0, kills = 0;
        while (System.currentTimeMillis() < until) {
            if (rnd.nextInt(3) == 0) {
                publicationChange(rnd);
            }
            narrow(rnd, nodes);
            if (++changes % 40 == 0) {
                kills += a.killListener();
            }
            truths.put(changes, truth(nodes));
            done.set(changes);
        }
        stop.set(true);
        for (Thread t : probers) {
            t.join();
        }
        System.out.println("epoch narrowing: " + changes + " narrowing changes, " + probes.get() + " card probes on two nodes, " + visibleChecked.get()
                + " usable VisibleNow probes checked, " + kills + " listener kills, " + leaks.size() + " leaks");
        assertEquals(List.of(), leaks.size() > 5 ? leaks.subList(0, 5) : leaks);
    }

    /**
     * VisibleNow's connections are terminated from the server side again and again while document windows open and shut every few hundred
     * milliseconds: a round that fails after taking due boundaries off its queue must never leave a view that is usable and wrong.
     */
    @Test
    void aFailedRoundAtAWindowBoundaryNeverLeavesAUsableWrongView() throws Exception {
        EpochWorld.Node v = world.node("vkill", true);
        try {
            assertTrue(v.clock.awaitListening(10_000));
            Random rnd = new Random(SEED + 3);
            try (Connection c = world.ds.getConnection()) {
                for (UUID vol : world.volumes) {
                    int ver = versions.merge(vol, 1, Integer::sum);
                    event(c, card(c, vol, ver, null, null), "PUBLISHED");
                }
            }
            AtomicBoolean stop = new AtomicBoolean();
            AtomicLong kills = new AtomicLong();
            Thread killer = Thread.ofPlatform().start(() -> {
                Random r = new Random();
                while (!stop.get()) {
                    try (Connection c = world.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                            "SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE application_name = 'suci-server/vkill' "
                                    + "AND datname = current_database()")) {
                        rs.next();
                        kills.addAndGet(rs.getInt(1));
                        Thread.sleep(20 + r.nextInt(150));
                    } catch (Exception e) {
                        return;
                    }
                }
            });
            long checked = 0, usable = 0;
            List<String> wrong = new ArrayList<>();
            long until = System.currentTimeMillis() + 8_000;
            while (System.currentTimeMillis() < until) {
                if (rnd.nextInt(4) == 0) {
                    UUID vol = world.volumes.get(rnd.nextInt(world.volumes.size()));
                    try (Connection c = world.ds.getConnection()) {
                        c.setAutoCommit(false);
                        try (PreparedStatement ps = c.prepareStatement("UPDATE volume_windows SET tx_to = now() WHERE volume_node_id = ? AND tx_to IS NULL")) {
                            ps.setObject(1, vol);
                            ps.executeUpdate();
                        }
                        try (PreparedStatement ps = c.prepareStatement("INSERT INTO volume_windows (volume_node_id, effective_at, expires_at, set_by) "
                                + "VALUES (?, ?, ?, 'test')")) {
                            Instant soon = Instant.now().plusMillis(100 + rnd.nextInt(600));
                            ps.setObject(1, vol);
                            ps.setObject(2, rnd.nextBoolean() ? ts(soon) : null);
                            ps.setObject(3, rnd.nextBoolean() ? ts(soon.plusMillis(200 + rnd.nextInt(400))) : null);
                            ps.executeUpdate();
                        }
                        c.commit();
                    }
                }
                Visible p = visibleProbe(v, world.ds);
                checked++;
                if (p.usable) {
                    usable++;
                    if (!p.same) {
                        wrong.add("VisibleNow " + p.cached + " but the database " + p.sql);
                    }
                }
            }
            stop.set(true);
            killer.join();
            long recovered = lag(v, world.ds);
            System.out.println("epoch VisibleNow under kills: " + kills.get() + " backends terminated, " + v.visible.failedRounds + " failed rounds, " + checked
                    + " probes, " + usable + " usable, " + wrong.size() + " wrong; usable again " + recovered + " ms after");
            assertTrue(wrong.isEmpty(), "usable and wrong: " + (wrong.size() > 3 ? wrong.subList(0, 3) : wrong));
            assertTrue(v.visible.failedRounds > 0, "rounds did fail, so the path was exercised");
            assertTrue(recovered < 10_000, "it recovers once the kills stop");
        } finally {
            v.close();
        }
    }

    /** What failing closed costs: the same card-scope lookups with the listener up (cached) and down (every lookup computed). */
    @Test
    void failingClosedCostIsMeasured() throws Exception {
        EpochWorld.Node down = world.node("never-listens", false);
        try {
            long up = medianMicros(a, 400);
            long closed = medianMicros(down, 400);
            System.out.println("epoch fail-closed cost: card scope lookup median " + up + " µs with the listener up, " + closed + " µs while it is down");
            assertTrue(!down.clock.listening());
            assertEquals(0, down.access.scopes.size(), "nothing is cached while the listener is down");
        } finally {
            down.close();
        }
    }

    static long medianMicros(EpochWorld.Node n, int times) {
        long[] t = new long[times];
        for (int i = 0; i < times; i++) {
            String p = PRINCIPALS.get(i % PRINCIPALS.size());
            long s = System.nanoTime();
            n.access.scope(p, Permission.READ);
            t[i] = (System.nanoTime() - s) / 1_000;
        }
        Arrays.sort(t);
        return t[times / 2];
    }

    // ----------------------------------------------------------------------------------------------------------------------- comparing

    long compareAccess(EpochWorld.Node n, Random rnd, List<CallNumber> nodes, int step, List<String> wrong) {
        long compared = 0;
        Reading r = n.access.read();
        for (int i = 0; i < 4; i++) {
            String p = PRINCIPALS.get(rnd.nextInt(PRINCIPALS.size()));
            CardScope cached = n.access.scope(r, p, Permission.READ);
            CardScope truth = world.direct.scope(p, Permission.READ, NowAccess.at(r));
            compared++;
            if (!cached.allowed().equals(truth.allowed()) || !cached.denied().equals(truth.denied()) || !cached.identities().equals(truth.identities())) {
                wrong.add("step " + step + " node " + n.id + ": " + p + " card " + cached.allowed() + "-" + cached.denied() + ", the database "
                        + truth.allowed() + "-" + truth.denied());
            }
            for (int j = 0; j < 2; j++) {
                CallNumber node = nodes.get(rnd.nextInt(nodes.size()));
                compared += 2;
                Set<String> cp = n.access.permissionsAt(r, p, node), tp = Set.copyOf(world.direct.permissionsAt(p, node, NowAccess.at(r)));
                if (!cp.equals(tp)) {
                    wrong.add("step " + step + " node " + n.id + ": " + p + " at " + node + " permissions " + cp + ", the database " + tp);
                }
                Set<String> cr = n.access.rolesAt(r, p, node), tr = Set.copyOf(world.direct.rolesAt(p, node, NowAccess.at(r)));
                if (!cr.equals(tr)) {
                    wrong.add("step " + step + " node " + n.id + ": " + p + " at " + node + " roles " + cr + ", the database " + tr);
                }
            }
            compared++;
            Set<String> ci = n.access.installationPermissions(r, p), ti = Set.copyOf(world.direct.installationPermissions(p, NowAccess.at(r)));
            if (!ci.equals(ti)) {
                wrong.add("step " + step + " node " + n.id + ": " + p + " installation " + ci + ", the database " + ti);
            }
        }
        return compared;
    }

    record Visible(boolean usable, boolean same, List<Integer> cached, List<Integer> sql) {
    }

    /** The view first, then one statement with the log head, the clock and the rule's answer: the order a consumer's confirm step uses. */
    static Visible visibleProbe(EpochWorld.Node n) throws SQLException {
        return visibleProbe(n, n.ds);
    }

    /** {@link #visibleProbe(EpochWorld.Node)} with the statement on {@code ds} (another pool, when the node's own is being cut). */
    static Visible visibleProbe(EpochWorld.Node n, javax.sql.DataSource ds) throws SQLException {
        VisibleNow.View v = n.visible.view();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT COALESCE((SELECT max(position) FROM publication_log), 0), now(), ARRAY(SELECT f.card_no FROM (" + VisibleNow.FULL + ") f ORDER BY 1)")) {
            rs.next();
            boolean usable = n.visible.usable(v, rs.getLong(1), rs.getObject(2, OffsetDateTime.class).toInstant());
            List<Integer> sql = new ArrayList<>();
            for (Long l : (Long[]) rs.getArray(3).getArray()) {
                sql.add(l.intValue());
            }
            List<Integer> cached = new ArrayList<>();
            for (int x : v.cards().toArray()) {
                cached.add(x);
            }
            return new Visible(usable, cached.equals(sql), cached, sql);
        }
    }

    /** Milliseconds until the node's VisibleNow is usable again. */
    static long lag(EpochWorld.Node n) throws Exception {
        return lag(n, n.ds);
    }

    static long lag(EpochWorld.Node n, javax.sql.DataSource ds) throws Exception {
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < 10_000) {
            if (visibleProbe(n, ds).usable) {
                break;
            }
            Thread.sleep(10);
        }
        return System.currentTimeMillis() - start;
    }

    static Set<CallNumber> covered(CardScope s, List<CallNumber> nodes) {
        Set<CallNumber> out = new TreeSet<>((x, y) -> x.ltree().compareTo(y.ltree()));
        for (CallNumber n : nodes) {
            if (s.covers(n)) {
                out.add(n);
            }
        }
        return out;
    }

    static Map<String, Set<CallNumber>> truth(List<CallNumber> nodes) {
        Map<String, Set<CallNumber>> out = new HashMap<>();
        Reading r = a.access.read();
        for (String p : PRINCIPALS) {
            out.put(p, covered(world.direct.scope(p, Permission.READ, NowAccess.at(r)), nodes));
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------------------- changing

    void accessChange(Random rnd) {
        List<CallNumber> nodes = nodes();
        CallNumber node = nodes.get(rnd.nextInt(nodes.size()));
        String p = PRINCIPALS.get(rnd.nextInt(PRINCIPALS.size()));
        Instant soon = Instant.now().plusMillis(150 + rnd.nextInt(1_200));
        Instant from = rnd.nextInt(4) == 0 ? soon : Instant.now();
        switch (rnd.nextInt(9)) {
            case 0, 1 -> grant(p, node, Effect.ALLOW, from, null);
            case 2 -> grant(p, node, Effect.DENY, from, null);
            case 3 -> {
                if (!openLines.isEmpty()) {
                    UUID id = openLines.remove(rnd.nextInt(openLines.size()));
                    openAllows.remove(id);
                    tryRun(() -> world.direct.endGrant(id, rnd.nextBoolean() ? null : soon, "root", "test"));
                }
            }
            case 4 -> tryRun(() -> addMember(GROUPS.get(rnd.nextInt(GROUPS.size())), PRINCIPALS.get(rnd.nextInt(PRINCIPALS.size())), from));
            case 5 -> {
                if (!memberships.isEmpty()) {
                    String[] m = memberships.remove(rnd.nextInt(memberships.size()));
                    tryRun(() -> world.direct.endMembership(m[0], m[1], rnd.nextBoolean() ? null : soon));
                }
            }
            case 6 -> tryRun(() -> {
                RoleAssignment ra = world.direct.assignRole(USERS.get(rnd.nextInt(USERS.size())), rnd.nextBoolean() ? "reader" : "writer", node, from, "root");
                openRoles.add(ra.id());
            });
            case 7 -> {
                if (!openRoles.isEmpty()) {
                    UUID id = openRoles.remove(rnd.nextInt(openRoles.size()));
                    tryRun(() -> world.direct.endRole(id, rnd.nextBoolean() ? null : soon, "root"));
                }
            }
            default -> move(rnd);
        }
    }

    /**
     * Only changes that take access away (or that end it a moment later): ending an ALLOW line or a role, a DENY for a person or a group.
     * Never ending a DENY or a membership, since a group may carry a DENY and leaving it widens.
     */
    void narrow(Random rnd, List<CallNumber> nodes) {
        Instant soon = Instant.now().plusMillis(100 + rnd.nextInt(800));
        switch (rnd.nextInt(5)) {
            case 0 -> grant(PRINCIPALS.get(rnd.nextInt(PRINCIPALS.size())), nodes.get(rnd.nextInt(nodes.size())), Effect.DENY, Instant.now(), null);
            case 1 -> {
                if (!openAllows.isEmpty()) {
                    UUID id = openAllows.remove(rnd.nextInt(openAllows.size()));
                    openLines.remove(id);
                    tryRun(() -> world.direct.endGrant(id, rnd.nextBoolean() ? null : soon, "root", "test"));
                }
            }
            case 2 -> grant(GROUPS.get(rnd.nextInt(GROUPS.size())), nodes.get(rnd.nextInt(nodes.size())), Effect.DENY, Instant.now(), null);
            case 3 -> {
                if (!openRoles.isEmpty()) {
                    UUID id = openRoles.remove(rnd.nextInt(openRoles.size()));
                    tryRun(() -> world.direct.endRole(id, rnd.nextBoolean() ? null : soon, "root"));
                }
            }
            default -> tryRun(() -> {
                try (Connection c = world.ds.getConnection(); Statement st = c.createStatement()) {
                    st.execute("UPDATE principals SET active = false WHERE principal_id = 'nobody'");   // a bump that changes nothing
                }
            });
        }
    }

    void grant(String p, CallNumber node, Effect effect, Instant from, Instant to) {
        tryRun(() -> {
            UUID id = world.direct.grant(new AclEntry(null, node, p, Permission.READ, effect, from, to, "root", "test")).id();
            openLines.add(id);
            if (effect == Effect.ALLOW) {
                openAllows.add(id);
            }
        });
    }

    void addMember(String group, String member, Instant from) {
        world.direct.addMember(group, member, from);
        memberships.add(new String[] {group, member});
    }

    void move(Random rnd) {
        int s = rnd.nextInt(world.stacks.size());
        CallNumber from = world.stacks.get(s);
        CallNumber wing = world.wings.get(rnd.nextInt(world.wings.size()));
        CallNumber to = CallNumber.parse(from.rdns().getFirst().type() + "=" + from.rdns().getFirst().value() + "," + wing);
        if (!to.equals(from)) {
            tryRun(() -> {
                new PgStacks(world.ds).move(from, to, "root");
                world.stacks.set(s, to);
            });
        }
    }

    void publicationChange(Random rnd) throws SQLException {
        UUID vol = world.volumes.get(rnd.nextInt(world.volumes.size()));
        Instant soon = Instant.now().plusMillis(150 + rnd.nextInt(1_500));
        try (Connection c = world.ds.getConnection()) {
            c.setAutoCommit(false);
            switch (rnd.nextInt(8)) {
                case 0, 1, 2 -> {
                    int v = versions.merge(vol, 1, Integer::sum);
                    Instant effective = rnd.nextInt(5) == 0 ? soon : null;
                    Instant expires = rnd.nextInt(5) == 0 ? (effective == null ? soon : effective.plusMillis(300 + rnd.nextInt(1_000))) : null;
                    UUID card = card(c, vol, v, effective, expires);
                    if (rnd.nextInt(6) != 0) {                            // most are published; some wait, as a held Edition does
                        event(c, card, "PUBLISHED");
                    }
                    cards.add(card);
                }
                case 3 -> {
                    if (!cards.isEmpty()) {
                        UUID card = cards.get(rnd.nextInt(cards.size()));
                        event(c, card, "QUARANTINED");
                        quarantined.add(card);
                    }
                }
                case 4 -> {
                    if (!quarantined.isEmpty()) {
                        PgDock.released(c, quarantined.remove(rnd.nextInt(quarantined.size())), "test", "{}");
                    }
                }
                case 5 -> {
                    if (!cards.isEmpty()) {
                        event(c, cards.get(rnd.nextInt(cards.size())), rnd.nextInt(3) == 0 ? "SHREDDED" : rnd.nextBoolean() ? "SUPERSEDED" : "HELD");
                    }
                }
                default -> {
                    try (PreparedStatement ps = c.prepareStatement("UPDATE volume_windows SET tx_to = now() WHERE volume_node_id = ? AND tx_to IS NULL")) {
                        ps.setObject(1, vol);
                        ps.executeUpdate();
                    }
                    Instant effective = null, expires = null;
                    switch (rnd.nextInt(4)) {
                        case 0 -> expires = soon;
                        case 1 -> effective = soon;
                        case 2 -> expires = Instant.now().minusSeconds(1);
                        default -> {
                        }
                    }
                    try (PreparedStatement ps = c.prepareStatement("INSERT INTO volume_windows (volume_node_id, effective_at, expires_at, set_by) VALUES (?, ?, ?, 'test')")) {
                        ps.setObject(1, vol);
                        ps.setObject(2, ts(effective));
                        ps.setObject(3, ts(expires));
                        ps.executeUpdate();
                    }
                }
            }
            c.commit();
        }
    }

    static UUID card(Connection c, UUID vol, int v, Instant effective, Instant expires) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, effective_at, expires_at, sha256, "
                + "signature, signing_key_id, signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) VALUES (?, ?, ?, ?, ?, "
                + "repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:g') RETURNING card_id")) {
            ps.setObject(1, vol);
            ps.setInt(2, v);
            ps.setString(3, "v=" + v + "," + vol);
            ps.setObject(4, ts(effective));
            ps.setObject(5, ts(expires));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return (UUID) rs.getObject(1);
            }
        }
    }

    static void event(Connection c, UUID card, String kind) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor) VALUES (?, ?, 'test')")) {
            ps.setObject(1, card);
            ps.setString(2, kind);
            ps.executeUpdate();
        }
    }

    static OffsetDateTime ts(Instant t) {
        return t == null ? null : t.atOffset(ZoneOffset.UTC);
    }

    static List<CallNumber> nodes() {
        List<CallNumber> out = new ArrayList<>();
        try (Connection c = world.ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT call_number FROM library_nodes ORDER BY ltree_path")) {
            while (rs.next()) {
                out.add(CallNumber.parse(rs.getString(1)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        out.add(CallNumber.parse("cn=Ghost,ou=S0,ou=W0,o=Bank"));          // a node that does not exist answers like any other
        return out;
    }

    interface Change {
        void run() throws Exception;
    }

    void tryRun(Change change) {
        try {
            change.run();
        } catch (Exception e) {
            refused++;                                                   // the store's own rules (cycles, duties, a name in use)
        }
    }
}
