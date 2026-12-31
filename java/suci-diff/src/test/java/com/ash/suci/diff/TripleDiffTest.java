// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The triples section (S16 §1): a set difference by value within each class of graph; a single-valued predicate with a new object is
 * CHANGED; blank nodes compared after canonical labelling, and past the labelling bound replaced whole and the diff coarse.
 */
class TripleDiffTest {

    static final long A = 1, B = 2;                                           // side a's and side b's Edition graphs
    static final long S = 10, P = 20, Q = 21, R = 22, O1 = 30, O2 = 31, O3 = 32;

    static Ref.Quad qa(long s, long p, long o) {
        return new Ref.Quad(A, s, p, o);
    }

    static Ref.Quad qb(long s, long p, long o) {
        return new Ref.Quad(B, s, p, o);
    }

    static List<ItemKind> kinds(TripleDiff.Result r) {
        return r.items().stream().map(TripleDiff.Pending::kind).toList();
    }

    @Test
    void aSetDifferenceByValueAcrossTheTwoGraphs() {
        TripleDiff.Result r = TripleDiff.diff(List.of(qa(S, P, O1), qa(S, Q, O2)), List.of(qb(S, P, O1), qb(S, Q, O3)), Fx.NONE);
        assertEquals(List.of(ItemKind.REMOVED, ItemKind.ADDED), kinds(r), "the statement both graphs hold is no item");
        assertEquals(qa(S, Q, O2), r.items().get(0).a());
        assertEquals(qb(S, Q, O3), r.items().get(1).b());
        assertFalse(r.coarse());
    }

    @Test
    void aSingleValuedPredicateWithANewObjectIsChanged() {
        TripleDiff.Result r = TripleDiff.diff(List.of(qa(S, Q, O2)), List.of(qb(S, Q, O3)), Fx.terms(Set.of(), Set.of(Q)));
        assertEquals(List.of(new TripleDiff.Pending(ItemKind.CHANGED, qa(S, Q, O2), qb(S, Q, O3))), r.items());
        TripleDiff.Result two = TripleDiff.diff(List.of(qa(S, Q, O1), qa(S, Q, O2)), List.of(qb(S, Q, O3)), Fx.terms(Set.of(), Set.of(Q)));
        assertEquals(List.of(ItemKind.REMOVED, ItemKind.REMOVED, ItemKind.ADDED), kinds(two), "two old objects are not one change");
    }

    @Test
    void aStatementInAnotherClassOfGraphIsAnotherStatement() {
        TripleDiff.Result r = TripleDiff.diff(List.of(qa(S, P, O1)), List.of(qb(S, P, O1), new Ref.Quad(100, S, P, O1)), Fx.NONE);
        assertEquals(List.of(new TripleDiff.Pending(ItemKind.ADDED, null, new Ref.Quad(100, S, P, O1))), r.items(), "routed to a Domain KG");
    }

    /** Two graphs the same but for the names of their blank nodes are the same. */
    @Test
    void blankNodesAreComparedAfterCanonicalLabelling() {
        Terms t = Fx.terms(Set.of(91L, 92L, 93L, 94L, 81L, 82L, 83L, 84L), Set.of());
        List<Ref.Quad> a = List.of(qa(S, P, 91), qa(91, Q, O1), qa(91, R, 92), qa(92, Q, O2), qa(S, P, 93), qa(93, Q, O1), qa(93, R, 94), qa(94, Q, O3));
        List<Ref.Quad> b = List.of(qb(S, P, 83), qb(83, Q, O1), qb(83, R, 84), qb(84, Q, O3), qb(S, P, 81), qb(81, Q, O1), qb(81, R, 82), qb(82, Q, O2));
        TripleDiff.Result same = TripleDiff.diff(a, b, t);
        assertTrue(same.items().isEmpty(), "isomorphic: no item");
        assertFalse(same.coarse());
        List<Ref.Quad> changed = new ArrayList<>(b);
        changed.set(7, qb(82, Q, O1));
        TripleDiff.Result r = TripleDiff.diff(a, changed, t);
        assertFalse(r.items().isEmpty());
        assertFalse(r.coarse());
    }

    /**
     * Ground statements beside a blank-node component are compared on their own: a changed ground object is the only item, and the component,
     * the same on both sides but for its names, is none (the labeller once threw on a ground statement in a graph with blank nodes).
     */
    @Test
    void groundStatementsBesideBlankNodesAreComparedOnTheirOwn() {
        Terms multi = Fx.terms(Set.of(91L, 81L), Set.of()), single = Fx.terms(Set.of(91L, 81L), Set.of(Q));
        List<Ref.Quad> a = List.of(qa(S, Q, O1), qa(S, P, 91), qa(91, Q, O1));
        List<Ref.Quad> b = List.of(qb(S, Q, O2), qb(S, P, 81), qb(81, Q, O1));
        TripleDiff.Result r = TripleDiff.diff(a, b, multi);
        assertFalse(r.coarse());
        assertEquals(List.of(new TripleDiff.Pending(ItemKind.REMOVED, qa(S, Q, O1), null), new TripleDiff.Pending(ItemKind.ADDED, null, qb(S, Q, O2))),
                r.items(), "only the ground change; nothing for the blank component");
        TripleDiff.Result c = TripleDiff.diff(a, b, single);
        assertFalse(c.coarse());
        assertEquals(List.of(new TripleDiff.Pending(ItemKind.CHANGED, qa(S, Q, O1), qb(S, Q, O2))), c.items(), "a single-valued predicate: CHANGED");
    }

    /** The mirror: the ground statements equal, one statement of the blank component changed: only the blank items, nothing for the ground ones. */
    @Test
    void aChangedBlankStatementBesideEqualGroundStatementsIsTheOnlyItem() {
        Terms t = Fx.terms(Set.of(91L, 81L), Set.of());
        List<Ref.Quad> a = List.of(qa(S, Q, O1), qa(S, P, 91), qa(91, Q, O1));
        List<Ref.Quad> b = List.of(qb(S, Q, O1), qb(S, P, 81), qb(81, Q, O2));
        TripleDiff.Result r = TripleDiff.diff(a, b, t);
        assertFalse(r.coarse());
        assertFalse(r.items().isEmpty());
        for (TripleDiff.Pending p : r.items()) {
            Ref.Quad q = p.a() != null ? p.a() : p.b();
            assertTrue(q.subject() == 91 || q.subject() == 81 || q.object() == 91 || q.object() == 81, "a blank statement only: " + p);
        }
    }

    /** A blank node added elsewhere leaves an untouched component's labels alone: one addition, nothing removed (S16 review B2). */
    @Test
    void anUntouchedBlankNodeComponentKeepsItsLabels() {
        Terms t = Fx.terms(Set.of(91L, 81L, 82L), Set.of());
        TripleDiff.Result r = TripleDiff.diff(List.of(qa(91, P, O1)), List.of(qb(81, P, O1), qb(82, Q, O2)), t);
        assertEquals(List.of(ItemKind.ADDED), kinds(r), "only the new blank node's statement");
        assertEquals(82L, r.items().getFirst().b().subject());
        assertFalse(r.coarse());
    }

    /** Identical leaf blank nodes are counted, not individualised one against another: a third copy is one addition, and many stay cheap. */
    @Test
    void identicalBlankNodeComponentsAreCountedCheaply() {
        Set<Long> blanks = new HashSet<>();
        List<Ref.Quad> a = new ArrayList<>(), b = new ArrayList<>();
        for (long i = 0; i < 40; i++) {
            blanks.add(500 + i);
            blanks.add(700 + i);
            a.add(qa(500 + i, P, O1));
            b.add(qb(700 + i, P, O1));
        }
        blanks.add(799L);
        b.add(qb(799, P, O1));
        TripleDiff.Result r = TripleDiff.diff(a, b, Fx.terms(blanks, Set.of()));
        assertEquals(List.of(ItemKind.ADDED), kinds(r));
        assertFalse(r.coarse(), "forty identical leaves are forty labellings of one node, not forty factorial");
    }

    /** Blank nodes no colour tells apart (the graph's automorphisms) still label one way: every choice gives the same graph. */
    @Test
    void tiedBlankNodesLabelTheSameWay() {
        Terms t = Fx.terms(Set.of(91L, 92L, 81L, 82L), Set.of());
        TripleDiff.Result r = TripleDiff.diff(List.of(qa(S, P, 91), qa(S, P, 92), qa(91, Q, 92)), List.of(qb(S, P, 82), qb(S, P, 81), qb(82, Q, 81)), t);
        assertTrue(r.items().isEmpty());
        TripleDiff.Result ring = TripleDiff.diff(List.of(qa(91, P, 92), qa(92, P, 91)), List.of(qb(81, P, 82), qb(82, P, 81)), t);
        assertTrue(ring.items().isEmpty());
    }

    /** Past the labelling bound the blank-node statements of that class are replaced whole and the diff says coarse; the others are compared. */
    @Test
    void pastTheLabellingBoundBlankStatementsAreReplaced() {
        int n = 2_000;
        Set<Long> blanks = new HashSet<>();
        List<Ref.Quad> a = new ArrayList<>(), b = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            blanks.add(1_000L + i);
            blanks.add(5_000L + i);
        }
        for (int i = 0; i + 1 < n; i++) {                                    // a chain: colours reach its middle only after n / 2 rounds
            a.add(qa(1_000L + i, P, 1_001L + i));
            b.add(qb(5_000L + i, P, 5_001L + i));
        }
        a.add(qa(S, Q, O1));
        b.add(qb(S, Q, O1));
        b.add(qb(S, Q, O2));
        TripleDiff.Result r = TripleDiff.diff(a, b, Fx.terms(blanks, Set.of()));
        assertTrue(r.coarse());
        assertEquals(n - 1, r.items().stream().filter(i -> i.kind() == ItemKind.REMOVED).count());
        assertEquals(n, r.items().stream().filter(i -> i.kind() == ItemKind.ADDED).count(), "every blank statement, and the one real addition");
        assertTrue(r.items().stream().anyMatch(i -> qb(S, Q, O2).equals(i.b())));
    }
}
