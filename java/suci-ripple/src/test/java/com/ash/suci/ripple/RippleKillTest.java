// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.diff.Cause;
import com.ash.suci.diff.DiffItem;
import com.ash.suci.diff.ItemKind;
import com.ash.suci.diff.Ref;
import com.ash.suci.diff.Section;
import com.ash.suci.persistence.PgCluster;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * S16 §6, correctness: "a ripple job killed 20 times at random leaves the same tasks as a clean run, each once". Two runs alike in all but
 * their figures: one (C) is worked cleanly, counting the statements it takes; the other (K) is killed 20 times, each time at a statement drawn
 * at random from that count (the connection's next statement or commit fails, and the transaction is lost as a dead node's would be), then
 * worked to the end. Both must leave the same tasks (kind, assignee and the document by name), each once, and the same withheld count.
 */
class RippleKillTest {

    static final Duration TTL = Duration.ofMinutes(5);
    static final int KILLS = 20;

    static RippleTestDatabase db;
    static RippleWorld w;
    static PgCluster cluster;
    static Killer killer;

    @BeforeAll
    static void setUp() throws SQLException {
        db = RippleTestDatabase.create();
        w = new RippleWorld(db.ds);
        cluster = new PgCluster(db.ds);
        cluster.join("m1", "a1", "t");
        killer = new Killer(db.ds);
    }

    @AfterAll
    static void tearDown() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    /** Fails the statement (or commit) after the armed number of them, on every connection it hands out, until disarmed. */
    static final class Killer {
        final DataSource real;
        final AtomicLong steps = new AtomicLong();
        volatile long limit = Long.MAX_VALUE;

        Killer(DataSource real) {
            this.real = real;
        }

        void arm(long at) {
            steps.set(0);
            limit = at;
        }

        long disarm() {
            limit = Long.MAX_VALUE;
            return steps.getAndSet(0);
        }

        void step() throws SQLException {
            if (steps.incrementAndGet() > limit) {
                throw new SQLException("killed");
            }
        }

        DataSource ds() {
            return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (p, m, a) -> {
                Object r = call(real, m, a);
                return r instanceof Connection c ? connection(c) : r;
            });
        }

        Connection connection(Connection c) {
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (p, m, a) -> {
                if (m.getName().equals("commit")) {
                    step();
                }
                Object r = call(c, m, a);
                if (r instanceof CallableStatement s) {
                    return statement(s, CallableStatement.class);
                }
                if (r instanceof PreparedStatement s) {
                    return statement(s, PreparedStatement.class);
                }
                if (r instanceof Statement s) {
                    return statement(s, Statement.class);
                }
                return r;
            });
        }

        Object statement(Statement s, Class<?> type) {
            return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {type}, (p, m, a) -> {
                if (m.getName().startsWith("execute")) {
                    step();
                }
                return call(s, m, a);
            });
        }

        static Object call(Object target, Method m, Object[] a) throws Throwable {
            try {
                return m.invoke(target, a);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }

    /** A policy @1 → @2 with this figure, three documents quoting it (two owners and one behind the wall) and its diff; @2 published. */
    static UUID scenario(String tag, String old, String now) throws SQLException {
        CallNumber policy = w.volume(RippleWorld.POLS, "Policy" + tag);
        UUID p1 = w.card(policy, 1);
        w.fact(p1, 1, 0, RippleWorld.VAR, RippleWorld.DESK_SUBJECT, old, "EUR");
        w.chunk(p1, 0, tag.equals("K") ? "a".repeat(64) : "b".repeat(64));
        w.chunked(p1);
        w.publish(p1);
        for (String[] d : List.of(new String[] {"One", "owen", null}, new String[] {"Two", null, "procs"})) {
            CallNumber v = w.volume(RippleWorld.PROCS, d[0] + tag);
            UUID card = w.card(v, 1);
            w.fact(card, 1, 0, RippleWorld.VAR, null, old, "EUR");
            w.publish(card);
            w.owner(v, d[1], d[2]);
        }
        CallNumber walled = w.volume(RippleWorld.DESK, "Walled" + tag);
        UUID wc = w.card(walled, 1);
        w.fact(wc, 1, 0, RippleWorld.VAR, null, old, "EUR");
        w.publish(wc);
        w.owner(walled, "wally", null);
        UUID p2 = w.card(policy, 2);
        w.fact(p2, 1, 0, RippleWorld.VAR, RippleWorld.DESK_SUBJECT, now, "EUR");
        w.chunk(p2, 0, tag.equals("K") ? "c".repeat(64) : "d".repeat(64));
        w.chunked(p2);
        w.diff(policy, p1, p2, List.of(new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 0), new Ref.Fact(1, 0), null)));
        w.publish(p2);
        return p2;
    }

    static RippleMatcher.Claim claim(UUID card) throws SQLException {
        RippleRun run;
        try (Connection c = db.ds.getConnection()) {
            run = RippleRuns.byCard(c, card);
        }
        assertNotNull(run, "a run for the Edition");
        long work = w.count("SELECT work_id FROM work_queue WHERE kind = 'ripple.run' AND payload ->> 'runId' = '" + run.run() + "'");
        return new RippleMatcher.Claim(work, run.run().toString(), 1);
    }

    /** The run's tasks with the scenario's tag taken out of the document's name: kind, assignee and document, sorted. */
    static List<String> tasks(UUID card, String tag) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT t.kind, coalesce(t.assignee_principal, ''), "
                + "coalesce(t.assignee_group, ''), coalesce(t.by_permission, ''), n.display_name FROM tasks t JOIN library_nodes n ON n.node_id = t.node_id "
                + "WHERE t.source_card = ? ORDER BY 5, 1")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1) + " " + rs.getString(2) + " " + rs.getString(3) + " " + rs.getString(4) + " "
                            + rs.getString(5).replace(tag, ""));
                }
            }
        }
        return out;
    }

    @Test
    void aRunKilledTwentyTimesAtRandomLeavesTheTasksOfACleanRunEachOnce() throws SQLException {
        UUID clean = scenario("C", "13000000", "11000000"), killed = scenario("K", "12000000", "10000000");
        PgBoundary boundary = new PgBoundary(w.access);
        RippleMatcher real = new RippleMatcher(db.ds, cluster, "m1", TTL, new PgDependents(), boundary::forRun, new PgVolumeOwners(db.ds, "m1"));
        RippleMatcher dying = new RippleMatcher(killer.ds(), cluster, "m1", TTL, new PgDependents(), boundary::forRun, new PgVolumeOwners(killer.ds(), "m1"));
        assertTrue(real.follow().holder(), "the matcher holds its lease");

        killer.arm(Long.MAX_VALUE);
        dying.work(claim(clean));                                         // the clean run, through the counting connections
        long total = killer.disarm();
        assertTrue(total > 2, "the clean run took " + total + " statements");

        Random random = new Random(16_2026L);
        List<Long> at = new ArrayList<>();
        for (int i = 0; i < KILLS; i++) {
            long k = 1 + random.nextLong(total);
            at.add(k);
            killer.arm(k);
            try {
                dying.work(claim(killed));
            } catch (SQLException | RuntimeException e) {
                // killed: the work's open transaction is lost with its connection, as a dead node's would be
            } finally {
                killer.disarm();
            }
        }
        real.work(claim(killed));                                         // the next node picks it up and finishes it

        assertEquals(RunState.DONE, runState(killed), "killed at " + at);
        assertEquals(tasks(clean, "C"), tasks(killed, "K"), "the same tasks as a clean run, killed at " + at);
        assertEquals(2, tasks(killed, "K").size(), "two tasks, the walled document none: " + tasks(killed, "K"));
        assertEquals(0, w.count("SELECT count(*) FROM (SELECT node_id FROM tasks WHERE source_card = '" + killed + "' GROUP BY node_id, kind HAVING count(*) > 1) x"),
                "each task once");
        assertEquals(w.count("SELECT withheld FROM ripple_runs WHERE card_id = '" + clean + "'"), w.count("SELECT withheld FROM ripple_runs WHERE card_id = '"
                + killed + "'"), "the same withheld count");
        assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE action = 'ripple.run' AND outcome = 'ALLOWED' AND target = '" + killed + "'"),
                "one ripple.run audit line for the run, written with its tasks");
    }

    static RunState runState(UUID card) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            return RippleRuns.byCard(c, card).state();
        }
    }
}
