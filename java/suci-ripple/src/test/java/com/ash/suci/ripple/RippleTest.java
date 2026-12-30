// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.keys.LocalMasterKey;
import com.ash.suci.diff.Cause;
import com.ash.suci.diff.DiffItem;
import com.ash.suci.diff.ItemKind;
import com.ash.suci.diff.Ref;
import com.ash.suci.diff.Section;
import com.ash.suci.persistence.PgCluster;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Impact Ripple (S16 §3, §6) on PostgreSQL, built from the schema file. The main scenario is the Test Strategy's: Market Risk Limits Policy @4 →
 * @5, VaR EUR 12m → 10m; two procedures quote 12m and reach their owners; a third behind a wall gets nothing and raises withheld by one; a
 * document citing the policy reaches the curators of its Stack; a Shelf pinning @4 gets a pin task through its Shelf; a document that cites a
 * procedure (two hops) gets nothing; an answer that used a changed passage gets a notice, one that used an unchanged passage none.
 */
class RippleTest {

    static final Duration TTL = Duration.ofMinutes(5);
    static final String H_OLD = "1".repeat(64), H_NEW = "2".repeat(64), H_SAME = "3".repeat(64);

    static RippleTestDatabase db;
    static RippleWorld w;
    static PgCluster cluster;
    static PgDependents dependents = new PgDependents();
    static PgBoundary boundary;
    static PgVolumeOwners owners;
    static RippleMatcher matcher;
    static Tasks tasks;
    static AnswerNotices notices;
    static RippleRuns runs;

    // the main scenario
    static CallNumber policy, proc1, proc2, walled, citer, far;
    static UUID p4, p5, proc1Card, walledCard, shelf, changedAnswer, unchangedAnswer;

    @BeforeAll
    static void setUp() throws SQLException {
        db = RippleTestDatabase.create();
        w = new RippleWorld(db.ds);
        cluster = new PgCluster(db.ds);
        cluster.join("m1", "a1", "t");
        boundary = new PgBoundary(w.access);
        owners = new PgVolumeOwners(db.ds, "m1");
        matcher = new RippleMatcher(db.ds, cluster, "m1", TTL, dependents, boundary::forRun, owners);
        tasks = new Tasks(db.ds, "m1", (provider, ref) -> new LocalMasterKey(ref, new byte[32]));
        notices = new AnswerNotices(db.ds);
        runs = new RippleRuns(db.ds);
        mainScenario();
    }

    @AfterAll
    static void tearDown() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    private static void mainScenario() throws SQLException {
        policy = w.volume(RippleWorld.POLS, "Policy");
        proc1 = w.volume(RippleWorld.PROCS, "Proc1");
        proc2 = w.volume(RippleWorld.PROCS, "Proc2");
        citer = w.volume(RippleWorld.PROCS, "Citer");
        far = w.volume(RippleWorld.PROCS, "Far");
        walled = w.volume(RippleWorld.DESK, "Walled");

        long entity = w.iri("urn:entity:limit-x"), pred = w.iri("urn:p:sets"), obj = w.iri("urn:entity:var"), other = w.iri("urn:entity:limit-y");
        long cites = w.iri("urn:p:cites"), mentions = w.iri("urn:p:mentions");

        p4 = w.card(policy, 4);
        w.fact(p4, 1, 0, RippleWorld.VAR, RippleWorld.DESK_SUBJECT, "12000000", "EUR");
        long g4 = w.graph(p4, policy, 4);
        w.quad(g4, entity, pred, obj);
        w.chunk(p4, 0, H_OLD);
        w.chunk(p4, 1, H_SAME);
        w.chunked(p4);
        w.publish(p4);

        proc1Card = dependentQuoting(proc1, "12000000", "EUR");
        w.owner(proc1, "owen", null);
        dependentQuoting(proc2, "12000000", "EUR");
        w.owner(proc2, null, "procs");
        walledCard = dependentQuoting(walled, "12000000", "EUR");
        w.owner(walled, "wally", null);
        UUID citerCard = w.card(citer, 1);
        long gc = w.graph(citerCard, citer, 1);
        long c = w.iri("urn:entity:citer");
        w.quad(gc, c, cites, w.iri(RippleWorld.editionIri(policy, 4)));
        w.quad(gc, c, mentions, entity);
        w.publish(citerCard);
        // two hops away: cites a procedure, and quotes the figure in another currency
        UUID farCard = w.card(far, 1);
        w.fact(farCard, 1, 0, RippleWorld.VAR, null, "12000000", "USD");
        long gf = w.graph(farCard, far, 1);
        w.quad(gf, w.iri("urn:entity:far"), cites, w.iri(RippleWorld.editionIri(proc1, 1)));
        w.publish(farCard);

        shelf = w.shelf(RippleWorld.OPS, "cara");
        w.pin(shelf, policy, p4);
        changedAnswer = w.answer("ann", shelf, p4, 0, H_OLD);
        unchangedAnswer = w.answer("ann", shelf, p4, 1, H_SAME);

        p5 = w.card(policy, 5);
        w.fact(p5, 1, 0, RippleWorld.VAR, RippleWorld.DESK_SUBJECT, "10000000", "EUR");
        long g5 = w.graph(p5, policy, 5);
        w.quad(g5, other, pred, obj);
        w.chunk(p5, 0, H_NEW);
        w.chunk(p5, 1, H_SAME);
        w.chunked(p5);
        w.diff(policy, p4, p5, List.of(
                new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 0), new Ref.Fact(1, 0), null),
                new DiffItem(Section.TRIPLES, 0, ItemKind.REMOVED, Cause.CONTENT, new Ref.Quad(g4, entity, pred, obj), null, null),
                new DiffItem(Section.TEXT, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Passage(0, H_OLD), new Ref.Passage(0, H_NEW), null)));
        w.publish(p5);
        ripple(matcher, p5);
    }

    /** A published Edition @1 of the Volume with one fact quoting VaR at this value; its card. */
    private static UUID dependentQuoting(CallNumber vol, String value, String currency) throws SQLException {
        UUID card = w.card(vol, 1);
        w.fact(card, 1, 0, RippleWorld.VAR, null, value, currency);
        w.publish(card);
        return card;
    }

    /** Follows the log and works the job of this card's run with {@code m}. */
    private static void ripple(RippleMatcher m, UUID card) throws SQLException {
        RippleMatcher.Follow f = matcher.follow();
        assertTrue(f.holder(), "the matcher holds its lease");
        UUID run = runOf(card).run();
        long work = w.count("SELECT work_id FROM work_queue WHERE kind = 'ripple.run' AND payload ->> 'runId' = '" + run + "'");
        m.work(new RippleMatcher.Claim(work, run.toString(), 1));
    }

    private static RippleRun runOf(UUID card) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            RippleRun r = RippleRuns.byCard(c, card);
            assertNotNull(r, "a run for the Edition");
            return r;
        }
    }

    private record TaskRow(String kind, UUID node, UUID shelf, String person, String group, String permission, UUID dependentCard) {
    }

    private static List<TaskRow> taskRows(UUID sourceCard) throws SQLException {
        List<TaskRow> out = new ArrayList<>();
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT kind, node_id, shelf_id, assignee_principal, assignee_group, "
                + "by_permission, dependent_card FROM tasks WHERE source_card = ? ORDER BY node_id, kind")) {
            ps.setObject(1, sourceCard);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new TaskRow(rs.getString(1), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5),
                            rs.getString(6), rs.getObject(7, UUID.class)));
                }
            }
        }
        return out;
    }

    private static TaskRow only(List<TaskRow> rows, String kind, UUID node) {
        List<TaskRow> found = rows.stream().filter(r -> r.kind().equals(kind) && r.node().equals(node)).toList();
        assertEquals(1, found.size(), kind + " for " + node + " in " + rows);
        return found.getFirst();
    }

    // -------------------------------------------------------------------------------------------------------------------------------- tests

    @Test
    void aPublishRipplesOneHopToEachKindOfDependent() throws SQLException {
        RippleRun run = runOf(p5);
        assertEquals(RunState.DONE, run.state());
        assertEquals(p4, run.previousCard());
        List<TaskRow> rows = taskRows(p5);
        assertEquals(4, rows.size(), rows.toString());
        TaskRow q1 = only(rows, "ripple.quote", w.node(proc1));
        assertEquals("owen", q1.person());
        assertEquals(proc1Card, q1.dependentCard(), "a task names the dependent Edition its references are in");
        TaskRow q2 = only(rows, "ripple.quote", w.node(proc2));
        assertEquals("procs", q2.group());
        TaskRow ci = only(rows, "ripple.citation", w.node(citer));
        assertEquals("content.curate", ci.permission(), "no owner: the curators of the document");
        only(rows, "ripple.pin", w.node(policy));
        assertTrue(rows.stream().noneMatch(r -> r.node().equals(sameNode(far))), "one hop: a document citing a procedure gets nothing");
        assertEquals(0, w.count("SELECT count(*) FROM tasks WHERE node_id = '" + w.node(far) + "'"));
        // the references are ids only: the dependent's fact and the diff item behind it
        assertEquals(1, w.count("SELECT count(*) FROM tasks WHERE node_id = '" + w.node(proc1) + "' AND detail @> '{\"facts\":[{\"card\":\"" + proc1Card
                + "\",\"tier\":1,\"ordinal\":0}],\"items\":[{\"section\":\"NUMBERS\",\"ordinal\":0}]}'"));
        // the owner reads both Editions: the old and the new value
        TaskView view = tasks.list(w.reader("owen", false), TaskState.OPEN, Tasks.MOST).stream()
                .filter(t -> t.document().equals(sameNode(proc1))).findFirst().orElseThrow();
        assertNotNull(view.source());
        assertEquals(4, view.source().previousEdition());
        TaskView.Change change = view.source().changes().getFirst();
        assertEquals(0, new BigDecimal("12000000").compareTo(change.old().value()));
        assertEquals(0, new BigDecimal("10000000").compareTo(change.now().value()));
    }

    private static UUID sameNode(CallNumber cn) {
        try {
            return w.node(cn);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aRunIsWrittenOnceHoweverOftenItIsWorked() throws SQLException {
        List<TaskRow> before = taskRows(p5);
        RippleRun run = runOf(p5);
        matcher.work(new RippleMatcher.Claim(-1, run.run().toString(), 2));
        assertEquals(0, matcher.follow().runs(), "following again schedules nothing new");
        assertEquals(before, taskRows(p5));
        assertEquals(1, w.count("SELECT count(*) FROM ripple_runs WHERE card_id = '" + p5 + "'"));
    }

    @Test
    void noTaskCrossesAReadBoundary() throws SQLException {
        UUID wall = w.node(walled);
        assertEquals(0, w.count("SELECT count(*) FROM tasks WHERE node_id = '" + wall + "' OR dependent_card = '" + walledCard + "'"), "no task, no row");
        assertEquals(0, w.count("SELECT count(*) FROM audit_log WHERE coalesce(target, '') IN ('" + wall + "', '" + walledCard + "') OR coalesce(detail::text, '') LIKE '%"
                + wall + "%' OR coalesce(detail::text, '') LIKE '%" + walledCard + "%'"), "no audit line names the hidden dependent");
        assertEquals(0, w.count("SELECT count(*) FROM audit_log WHERE action = 'ripple.run' AND detail::text LIKE '%withheld%'"));
        // the publisher sees the documents they can read, and nothing of the rest; one who reads everything sees no more, since nothing was stored
        Set<UUID> seen = tasks.affected(w.reader("pub", false), p5).stream().map(Tasks.Affected::document).collect(Collectors.toSet());
        assertEquals(Set.of(w.node(proc1), w.node(proc2), w.node(citer)), seen);
        Reader everything = new Reader("pub", false, Set.of(), Scope.ALL, Scope.NONE, Scope.NONE, false);
        assertEquals(tasks.affected(w.reader("pub", false), p5), tasks.affected(everything, p5));
        // only ripple.oversee reads the withheld count; anyone else gets the 404 of a missing run, word for word
        RippleRun whole = runs.get(w.reader("audra", true), p5);
        assertEquals(1, whole.withheld());
        assertFalse(whole.truncated());
        RippleException hidden = assertThrows(RippleException.class, () -> runs.get(w.reader("pub", false), p5));
        RippleException missing = assertThrows(RippleException.class, () -> runs.get(w.reader("audra", true), UUID.randomUUID()));
        assertEquals(RippleException.Kind.NOT_FOUND, hidden.kind());
        assertEquals(missing.getMessage(), hidden.getMessage());
        // an Edition the reader cannot read is a missing one
        assertThrows(RippleException.class, () -> tasks.affected(w.reader("wally", false), p5));
    }

    @Test
    void aPinTaskHasNoAssigneeAndIsReadThroughItsShelf() throws SQLException {
        TaskRow pin = only(taskRows(p5), "ripple.pin", w.node(policy));
        assertEquals(shelf, pin.shelf());
        assertNull(pin.person());
        assertNull(pin.group());
        assertNull(pin.permission());
        assertEquals(p4, pin.dependentCard(), "a pin's references are in the pinned Edition");
        TaskView seen = tasks.list(w.reader("cara", false), TaskState.OPEN, 50).stream().filter(t -> t.kind() == TaskKind.PIN).findFirst().orElseThrow();
        assertEquals(shelf, seen.shelf(), "the Shelf's editor (content.curate at its home) sees it");
        UUID id = seen.task();
        assertTrue(tasks.list(w.reader("owen", false), TaskState.OPEN, 50).stream().noneMatch(t -> t.kind() == TaskKind.PIN), "not an editor");
        RippleException e = assertThrows(RippleException.class, () -> tasks.get(w.reader("owen", false), id));
        assertEquals(RippleException.Kind.NOT_FOUND, e.kind());
        assertEquals(assertThrows(RippleException.class, () -> tasks.get(w.reader("owen", false), UUID.randomUUID())).getMessage(), e.getMessage());
    }

    @Test
    void anOwnerClosesATaskWithASealedNote() throws SQLException {
        Reader olga = w.reader("olga", false);
        TaskView t = tasks.list(olga, TaskState.OPEN, Tasks.MOST).stream().filter(x -> x.document().equals(sameNode(proc2))).findFirst().orElseThrow();
        assertThrows(RippleException.class, () -> tasks.close(olga, t.task(), TaskState.DONE, "Two sentences.\nNot one."));
        TaskView closed = tasks.close(olga, t.task(), TaskState.DONE, "The procedure now quotes the new limit.");
        assertEquals(TaskState.DONE, closed.state());
        assertEquals("The procedure now quotes the new limit.", closed.note());
        assertEquals(0, w.count("SELECT count(*) FROM tasks WHERE task_id = '" + t.task() + "' AND note_enc IS NULL"), "the note is sealed");
        RippleException again = assertThrows(RippleException.class, () -> tasks.close(olga, t.task(), TaskState.DISMISSED, "Again."));
        assertEquals(RippleException.Kind.INVALID, again.kind());
        assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE action = 'task.close' AND outcome = 'ALLOWED' AND target = '" + t.task() + "'"));
    }

    @Test
    void aNoticeGoesFromNewToSeenOnce() throws SQLException {
        Reader ann = w.reader("ann", false);
        List<AnswerNotices.Notice> mine = notices.list(ann);
        assertEquals(1, mine.size(), "the answer that used a changed passage, not the one that used an unchanged passage");
        AnswerNotices.Notice n = mine.getFirst();
        assertEquals(changedAnswer, n.answer());
        assertEquals("NEW", n.state());
        assertTrue(n.sentence().startsWith("An answer you received on ") && n.sentence().endsWith(" relied on a passage that has since changed."));
        assertEquals(0, w.count("SELECT count(*) FROM answer_notices WHERE answer_id = '" + unchangedAnswer + "'"));
        assertThrows(RippleException.class, () -> notices.seen(w.reader("bob", false), changedAnswer), "not bob's");
        assertTrue(notices.seen(ann, changedAnswer));
        assertFalse(notices.seen(ann, changedAnswer), "seen once");
        assertEquals("SEEN", notices.list(ann).getFirst().state());
        // an asker who can no longer read the passage's Volume gets no notice and no sign of one
        Reader lost = new Reader("ann", false, Set.of(), Scope.NONE, Scope.NONE, Scope.NONE, false);
        assertTrue(notices.list(lost).isEmpty());
        assertThrows(RippleException.class, () -> notices.seen(lost, changedAnswer));
    }

    @Test
    void extractorOnlyChangesStartNoRipple() throws SQLException {
        CallNumber pol = w.volume(RippleWorld.POLS, "Reread"), quoting = w.volume(RippleWorld.PROCS, "QuotesReread");
        UUID e1 = w.card(pol, 1);
        w.fact(e1, 2, 0, RippleWorld.VAR, null, "500", "EUR");
        w.chunk(e1, 0, H_SAME);
        w.publish(e1);
        UUID q = w.card(quoting, 1);
        w.fact(q, 1, 0, RippleWorld.VAR, null, "500", "EUR");
        w.publish(q);
        w.owner(quoting, "owen", null);
        UUID e2 = w.card(pol, 2);
        w.fact(e2, 2, 0, RippleWorld.VAR, null, "450", "EUR");
        w.chunk(e2, 0, H_SAME);
        w.chunked(e2);
        w.diff(pol, e1, e2, List.of(new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.EXTRACTOR, new Ref.Fact(2, 0), new Ref.Fact(2, 0), null)));
        w.publish(e2);
        ripple(matcher, e2);
        RippleRun run = runOf(e2);
        assertEquals(RunState.DONE, run.state());
        assertTrue(taskRows(e2).isEmpty(), "the reading changed, not the document");
        assertEquals(0, w.count("SELECT count(*) FROM answer_notices WHERE run_id = '" + run.run() + "'"));
        assertEquals(0, runs.get(w.reader("audra", true), e2).withheld());
    }

    @Test
    void aShredMidRunWritesNothingAboutTheShreddedEdition() throws SQLException {
        // a dependent shredded between the reading and the writing: its edge is dropped, the rest is written
        CallNumber pol = w.volume(RippleWorld.POLS, "Shredding");
        CallNumber kept = w.volume(RippleWorld.PROCS, "Kept"), gone = w.volume(RippleWorld.PROCS, "Gone");
        UUID s1 = w.card(pol, 1);
        w.fact(s1, 1, 0, RippleWorld.VAR, null, "7", "EUR");
        w.publish(s1);
        dependentQuoting(kept, "7", "EUR");
        w.owner(kept, "owen", null);
        UUID goneCard = dependentQuoting(gone, "7", "EUR");
        w.owner(gone, "owen", null);
        UUID s2 = w.card(pol, 2);
        w.fact(s2, 1, 0, RippleWorld.VAR, null, "8", "EUR");
        w.chunked(s2);
        UUID diff = w.diff(pol, s1, s2, List.of(new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 0), new Ref.Fact(1, 0), null)));
        w.publish(s2);
        matcher.follow();
        RippleMatcher.Plan plan = matcher.plan(started(s2, diff), true);
        assertEquals(2, plan.counted().size());
        w.shred(goneCard);
        assertTrue(matcher.commit(plan, -1));
        List<TaskRow> rows = taskRows(s2);
        assertEquals(1, rows.size(), rows.toString());
        assertEquals(w.node(kept), rows.getFirst().node());
        assertEquals(0, w.count("SELECT count(*) FROM tasks WHERE dependent_card = '" + goneCard + "'"));

        // the source shredded between the reading and the writing: the run fails and writes nothing
        CallNumber pol2 = w.volume(RippleWorld.POLS, "ShreddingSource"), quoting = w.volume(RippleWorld.PROCS, "QuotesShredded");
        UUID t1 = w.card(pol2, 1);
        w.fact(t1, 1, 0, RippleWorld.VAR, null, "9", "EUR");
        w.publish(t1);
        dependentQuoting(quoting, "9", "EUR");
        w.owner(quoting, "owen", null);
        UUID t2 = w.card(pol2, 2);
        w.fact(t2, 1, 0, RippleWorld.VAR, null, "10", "EUR");
        w.chunked(t2);
        UUID diff2 = w.diff(pol2, t1, t2, List.of(new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 0), new Ref.Fact(1, 0), null)));
        w.publish(t2);
        matcher.follow();
        RippleMatcher.Plan plan2 = matcher.plan(started(t2, diff2), true);
        assertEquals(1, plan2.counted().size());
        w.shred(t2);
        assertFalse(matcher.commit(plan2, -1));
        assertEquals(RunState.FAILED, runOf(t2).state());
        assertTrue(taskRows(t2).isEmpty());
    }

    /** The run of this card marked RUNNING with its diff, as a job does before it plans. */
    private static RippleRun started(UUID card, UUID diff) throws SQLException {
        w.exec("UPDATE ripple_runs SET state = 'RUNNING', started_at = now(), diff_id = '" + diff + "' WHERE card_id = '" + card + "'");
        return runOf(card);
    }

    @Test
    void theCapOnCountedEdgesTruncatesTheRun() throws SQLException {
        assertEquals(5_000, RippleVocabulary.MAX_EDGES);
        CallNumber pol = w.volume(RippleWorld.POLS, "Capped");
        UUID c1 = w.card(pol, 1);
        w.fact(c1, 1, 0, RippleWorld.VAR, null, "3", "EUR");
        w.publish(c1);
        List<UUID> nodes = new ArrayList<>();
        for (String name : List.of("CapA", "CapB", "CapC")) {
            CallNumber v = w.volume(RippleWorld.PROCS, name);
            dependentQuoting(v, "3", "EUR");
            w.owner(v, "owen", null);
            nodes.add(w.node(v));
        }
        UUID c2 = w.card(pol, 2);
        w.fact(c2, 1, 0, RippleWorld.VAR, null, "4", "EUR");
        w.chunked(c2);
        w.diff(pol, c1, c2, List.of(new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 0), new Ref.Fact(1, 0), null)));
        w.publish(c2);
        RippleMatcher capped = new RippleMatcher(db.ds, cluster, "m1", TTL, dependents, boundary::forRun, owners, 2);
        ripple(capped, c2);
        RippleRun run = runs.get(w.reader("audra", true), c2);
        assertTrue(run.truncated());
        List<UUID> written = taskRows(c2).stream().map(TaskRow::node).toList();
        assertEquals(2, written.size());
        List<UUID> firstTwo = new ArrayList<>(nodes);
        firstTwo.sort(RippleSql.UUID_ORDER);
        assertEquals(firstTwo.subList(0, 2), written, "the first counted edges in node id order");
    }

    @Test
    void aCuratorNamesAVolumesOwner() throws SQLException {
        CallNumber v = w.volume(RippleWorld.PROCS, "Owned");
        UUID id = w.node(v);
        assertEquals(new Owner.Curators(), owners.get(w.reader("cara", false), id));
        assertEquals(new Owner.Person("owen"), owners.set(w.reader("cara", false), id, new Owner.Person("owen")));
        assertEquals(new Owner.Group("procs"), owners.set(w.reader("cara", false), id, new Owner.Group("procs")));
        assertEquals(RippleException.Kind.FORBIDDEN, assertThrows(RippleException.class, () -> owners.set(w.reader("owen", false), id, new Owner.Person("owen"))).kind());
        assertEquals(RippleException.Kind.NOT_FOUND, assertThrows(RippleException.class, () -> owners.set(w.reader("wally", false), id, new Owner.Person("wally"))).kind());
        assertEquals(2, w.count("SELECT count(*) FROM audit_log WHERE action = 'volume.owner.set' AND outcome = 'ALLOWED' AND target = '" + id + "'"));
    }

    // ------------------------------------------------------------------------------------------------------------- the review's fixes (S16 review)

    private static UUID taskId(String kind, UUID node, UUID sourceCard) throws SQLException {
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT task_id FROM tasks WHERE kind = ? AND node_id = ? AND source_card = ?")) {
            ps.setString(1, kind);
            ps.setObject(2, node);
            ps.setObject(3, sourceCard);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), kind + " for " + node + " from " + sourceCard);
                return rs.getObject(1, UUID.class);
            }
        }
    }

    /** The reader {@link RippleWorld#reader} builds, without task.work anywhere. */
    private static Reader withoutTaskWork(String principal) {
        Reader r = w.reader(principal, false);
        return new Reader(principal, false, r.groups(), r.read(), r.curate(), Scope.NONE, false);
    }

    /** Edition {@code v} of a policy whose VaR fact went from the previous Edition's value to {@code value}, with its diff, published. */
    private static UUID nextEdition(CallNumber pol, int v, UUID previous, String value) throws SQLException {
        UUID e = w.card(pol, v);
        w.fact(e, 1, 0, RippleWorld.VAR, null, value, "EUR");
        w.chunked(e);
        w.diff(pol, previous, e, List.of(new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 0), new Ref.Fact(1, 0), null)));
        w.publish(e);
        return e;
    }

    /** B1: a task is shown only to someone who reads its source now; a curator of the document who does not gets the 404 of a missing task. */
    @Test
    void aTaskIsShownOnlyToThoseWhoReadItsSource() throws SQLException {
        w.exec("INSERT INTO principals (principal_id, kind, display_name) VALUES ('dora', 'USER', 'Dora')");
        w.grant(RippleWorld.OPS, "dora", Permission.CURATE);                // curates the citing document, reads nothing of Risk
        UUID id = taskId("ripple.citation", w.node(citer), p5);
        TaskView cara = tasks.get(w.reader("cara", false), id);
        assertNotNull(cara.source(), "the curator who reads the source sees the task and its source");
        assertTrue(cara.mayClose());
        RippleException hidden = assertThrows(RippleException.class, () -> tasks.get(w.reader("dora", false), id));
        RippleException missing = assertThrows(RippleException.class, () -> tasks.get(w.reader("dora", false), UUID.randomUUID()));
        assertEquals(RippleException.Kind.NOT_FOUND, hidden.kind());
        assertEquals(missing.getMessage(), hidden.getMessage());
        assertTrue(tasks.list(w.reader("dora", false), TaskState.OPEN, Tasks.MOST).isEmpty(), "nor is it listed");
    }

    /**
     * Ruling 5 and L5: a second ripple replaces the open tasks' references, for a null and a non-null shelf_id, without doubling them. L4: a
     * document already citing the new Edition's own @n is not flagged. L1: a Shelf's editor closes a pin without task.work, and the view says who
     * may close.
     */
    @Test
    void aSecondRippleReplacesTheOpenTasksReferences() throws SQLException {
        CallNumber pol = w.volume(RippleWorld.POLS, "Twice");
        CallNumber citing = w.volume(RippleWorld.PROCS, "CitesTwice"), fresh = w.volume(RippleWorld.PROCS, "CitesNewest");
        long cites = w.iri("urn:p:cites");
        UUID a1 = w.card(pol, 1);
        w.fact(a1, 1, 0, RippleWorld.VAR, null, "21", "EUR");
        w.publish(a1);
        UUID c1 = w.card(citing, 1);
        w.quad(w.graph(c1, citing, 1), w.iri("urn:entity:cites-twice"), cites, w.iri(RippleWorld.editionIri(pol, 1)));
        w.publish(c1);
        w.owner(citing, "owen", null);
        UUID f1 = w.card(fresh, 1);
        w.quad(w.graph(f1, fresh, 1), w.iri("urn:entity:cites-newest"), cites, w.iri(RippleWorld.editionIri(pol, 2)));
        w.publish(f1);
        w.owner(fresh, "owen", null);
        UUID board = w.shelf(RippleWorld.OPS, "cara");
        w.pin(board, pol, a1);

        UUID a2 = nextEdition(pol, 2, a1, "22");
        ripple(matcher, a2);
        UUID citation = taskId("ripple.citation", w.node(citing), a2);
        UUID pin = taskId("ripple.pin", w.node(pol), a2);
        assertEquals(0, w.count("SELECT count(*) FROM tasks WHERE node_id = '" + w.node(fresh) + "'"), "already citing @2: not stale");

        // the Shelf now pins @2; @3 is published
        w.exec("UPDATE shelf_members SET tx_to = now() WHERE shelf_id = '" + board + "' AND tx_to IS NULL");
        w.pin(board, pol, a2);
        UUID a3 = nextEdition(pol, 3, a2, "23");
        ripple(matcher, a3);
        assertEquals(citation, taskId("ripple.citation", w.node(citing), a3), "the same open task, its references replaced (null shelf_id)");
        assertEquals(pin, taskId("ripple.pin", w.node(pol), a3), "the same open pin task (non-null shelf_id)");
        assertEquals(1, w.count("SELECT count(*) FROM tasks WHERE node_id = '" + w.node(citing) + "' AND kind = 'ripple.citation'"));
        assertEquals(1, w.count("SELECT count(*) FROM tasks WHERE shelf_id = '" + board + "'"));
        assertEquals(2, w.count("SELECT count(*) FROM tasks WHERE task_id IN ('" + citation + "', '" + pin + "') AND replaced_at IS NOT NULL "
                + "AND source_card = '" + a3 + "'"));

        // L1: the view says who may close; a pin is closed by its Shelf's editor without task.work
        assertFalse(tasks.get(withoutTaskWork("owen"), citation).mayClose());
        assertEquals(RippleException.Kind.FORBIDDEN,
                assertThrows(RippleException.class, () -> tasks.close(withoutTaskWork("owen"), citation, TaskState.DONE, "Mine.")).kind());
        Reader editor = withoutTaskWork("cara");
        assertTrue(tasks.get(editor, pin).mayClose());
        TaskView closed = tasks.close(editor, pin, TaskState.DONE, "The Shelf now pins the newest Edition.");
        assertEquals(TaskState.DONE, closed.state());
        assertFalse(closed.mayClose(), "a closed task is closed by nobody");
    }

    /** B3: a run worked before its Edition is effective waits for the date, without counting the claim, and writes nothing yet. */
    @Test
    void aRunWaitsForItsEditionsEffectiveDate() throws SQLException {
        CallNumber pol = w.volume(RippleWorld.POLS, "Ahead");
        CallNumber quoting = w.volume(RippleWorld.PROCS, "QuotesAhead");
        UUID e1 = w.card(pol, 1);
        w.fact(e1, 1, 0, RippleWorld.VAR, null, "31", "EUR");
        w.publish(e1);
        dependentQuoting(quoting, "31", "EUR");
        w.owner(quoting, "owen", null);
        Instant effective = Instant.now().plus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        UUID e2;
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, "
                + "sha256, signature, signing_key_id, signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri, effective_at) "
                + "VALUES (?, 2, ?, repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', ?, ?) RETURNING card_id")) {
            ps.setObject(1, w.node(pol));
            ps.setString(2, "v=2," + pol);
            ps.setString(3, RippleWorld.editionIri(pol, 2));
            ps.setObject(4, effective.atOffset(java.time.ZoneOffset.UTC));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                e2 = rs.getObject(1, UUID.class);
            }
        }
        w.fact(e2, 1, 0, RippleWorld.VAR, null, "32", "EUR");
        w.chunked(e2);
        w.diff(pol, e1, e2, List.of(new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 0), new Ref.Fact(1, 0), null)));
        w.publish(e2);
        ripple(matcher, e2);
        RippleRun run = runOf(e2);
        assertEquals(RunState.PENDING, run.state(), "not finished: it waits");
        assertTrue(taskRows(e2).isEmpty());
        assertEquals(1, w.count("SELECT count(*) FROM work_queue WHERE kind = 'ripple.run' AND payload ->> 'runId' = '" + run.run() + "' AND state = 'READY' "
                + "AND available_at = '" + effective + "'::timestamptz AND attempts = 0"), "back on the queue until the effective date, the claim not counted");
    }

    /** Ruling 3: an Edition quarantined before its run is worked parks the run; its release queues the run again, which then writes its tasks. */
    @Test
    void aQuarantinedEditionRipplesWhenReleased() throws SQLException {
        CallNumber pol = w.volume(RippleWorld.POLS, "Held");
        CallNumber quoting = w.volume(RippleWorld.PROCS, "QuotesHeld");
        UUID h1 = w.card(pol, 1);
        w.fact(h1, 1, 0, RippleWorld.VAR, null, "41", "EUR");
        w.publish(h1);
        dependentQuoting(quoting, "41", "EUR");
        w.owner(quoting, "owen", null);
        UUID h2 = nextEdition(pol, 2, h1, "42");
        w.event(h2, "QUARANTINED");
        ripple(matcher, h2);
        RippleRun run = runOf(h2);
        assertEquals(RunState.PENDING, run.state(), "parked, not finished");
        assertTrue(taskRows(h2).isEmpty());
        assertEquals(0, w.count("SELECT count(*) FROM work_queue WHERE kind = 'ripple.run' AND payload ->> 'runId' = '" + run.run() + "' AND state IN ('READY', 'CLAIMED')"));

        w.event(h2, "RELEASED");
        assertTrue(matcher.follow().runs() >= 1, "the release queues the parked run again");
        long work = w.count("SELECT work_id FROM work_queue WHERE kind = 'ripple.run' AND payload ->> 'runId' = '" + run.run() + "' AND state = 'READY'");
        matcher.work(new RippleMatcher.Claim(work, run.run().toString(), 1));
        assertEquals(RunState.DONE, runOf(h2).state());
        assertEquals("owen", only(taskRows(h2), "ripple.quote", w.node(quoting)).person());
        assertEquals(1, w.count("SELECT count(*) FROM ripple_runs WHERE card_id = '" + h2 + "'"), "still one run for the Edition");
    }
}
