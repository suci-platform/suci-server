// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * The numbers section of {@code semantic-diff-1} (S16 §1, F-KNW-02), shown first. No model and no conversion.
 *
 * <p><b>One fact, several tiers.</b> Facts of one Edition that state the same thing (the same whole subject, concept and kind, or failing a
 * whole key the same span and kind) in different tiers are one fact: the tier S10's precedence prefers stands for it (Tier 1, then 2, then 3:
 * the deterministic reading before the statistical one and the model's), and the others are listed under it. Facts of one tier that state the
 * same thing twice stay apart.
 *
 * <p><b>Pairing</b>, in this order, each fact used once:
 * <ol>
 * <li>the same whole (subject, concept, kind) naming one fact on each side;</li>
 * <li>the same table cell ({@code table_ref}) in passages the text diff aligned, the k-th fact of the cell with the k-th;</li>
 * <li>the same kind at the same word offset in passages the text diff aligned, carried across a changed pair by its word alignment;</li>
 * <li>the rest ADDED or REMOVED.</li>
 * </ol>
 * A pair is CHANGED when the kind, op, value, upper value, date, unit, currency or as-of date differs (numbers by value: 12.0 is 12).
 *
 * <p><b>Cause.</b> EXTRACTOR when the fact lies in a passage whose text is the same on both sides (aligned by an equal hash) and the extractor
 * that read it moved: for a pair, the two facts' extractors differ; for an addition or a removal, the other side has no fact of that tier read
 * by the same extractor. A fact in no passage counts as in unchanged text only when the whole text is unchanged. Pure.
 */
final class NumberPairs {

    /** A numbers item before its ordinal; {@code parent} is the index in the list of the item it is listed under, or -1. */
    record Pending(ItemKind kind, Cause cause, Side.Fact a, Side.Fact b, int parent) {
    }

    private record Logical(Side.Fact lead, List<Side.Fact> under) {
    }

    private NumberPairs() {
    }

    static List<Pending> diff(List<Side.Passage> pa, List<Side.Passage> pb, List<Side.Fact> fa, List<Side.Fact> fb, TextDiff.Result text,
            boolean textUnchanged) {
        Context cx = new Context(pa, pb, fa, fb, text, textUnchanged);
        List<Logical> la = logical(fa), lb = logical(fb);
        int[] pairOfA = new int[la.size()];
        boolean[] usedB = new boolean[lb.size()];
        java.util.Arrays.fill(pairOfA, -1);

        // 1. the same whole key, naming one fact on each side
        Map<String, List<Integer>> keyA = byKey(la), keyB = byKey(lb);
        for (Map.Entry<String, List<Integer>> e : keyA.entrySet()) {
            List<Integer> other = keyB.get(e.getKey());
            if (e.getValue().size() == 1 && other != null && other.size() == 1) {
                pair(pairOfA, usedB, e.getValue().getFirst(), other.getFirst());
            }
        }

        // 2. the same table cell in aligned passages
        Map<String, List<Integer>> cellA = new TreeMap<>(), cellB = new TreeMap<>();
        for (int i = 0; i < la.size(); i++) {
            Side.Fact f = la.get(i).lead();
            int p = cx.indexA(f.passage());
            if (pairOfA[i] < 0 && f.tableRef() != null && p >= 0 && text.partner()[p] >= 0) {
                cellA.computeIfAbsent(pb.get(text.partner()[p]).ordinal() + "|" + f.tableRef(), k -> new ArrayList<>()).add(i);
            }
        }
        for (int j = 0; j < lb.size(); j++) {
            Side.Fact f = lb.get(j).lead();
            if (!usedB[j] && f.tableRef() != null && f.passage() != null) {
                cellB.computeIfAbsent(f.passage() + "|" + f.tableRef(), k -> new ArrayList<>()).add(j);
            }
        }
        for (Map.Entry<String, List<Integer>> e : cellA.entrySet()) {
            List<Integer> other = cellB.get(e.getKey());
            if (other == null) {
                continue;
            }
            List<Integer> xs = new ArrayList<>(e.getValue()), ys = new ArrayList<>(other);
            xs.sort(Comparator.comparing(i -> la.get(i).lead(), NumberPairs::byPlace));
            ys.sort(Comparator.comparing(j -> lb.get(j).lead(), NumberPairs::byPlace));
            for (int k = 0; k < Math.min(xs.size(), ys.size()); k++) {
                pair(pairOfA, usedB, xs.get(k), ys.get(k));
            }
        }

        // 3. the same kind at the same word offset in aligned passages
        Map<String, List<Integer>> atB = new HashMap<>();
        for (int j = 0; j < lb.size(); j++) {
            Side.Fact f = lb.get(j).lead();
            int p = cx.indexB(f.passage());
            if (!usedB[j] && p >= 0) {
                atB.computeIfAbsent(f.passage() + "|" + cx.wordB(p, f) + "|" + f.kind(), k -> new ArrayList<>()).add(j);
            }
        }
        for (List<Integer> js : atB.values()) {
            js.sort(Comparator.comparing(j -> lb.get(j).lead(), NumberPairs::byPlace));
        }
        for (int i = 0; i < la.size(); i++) {
            Side.Fact f = la.get(i).lead();
            int p = cx.indexA(f.passage());
            if (pairOfA[i] >= 0 || p < 0 || text.partner()[p] < 0 || !text.mapped()[p]) {
                continue;
            }
            int q = text.partner()[p];
            int wb = Words.map(text.words()[p], cx.wordA(p, f));
            List<Integer> js = atB.get(pb.get(q).ordinal() + "|" + wb + "|" + f.kind());
            if (js == null) {
                continue;
            }
            for (int j : js) {
                if (!usedB[j]) {
                    pair(pairOfA, usedB, i, j);
                    break;
                }
            }
        }

        // the items: each group is its preferred tier's item and the items listed under it
        List<List<Pending>> groups = new ArrayList<>();
        for (int i = 0; i < la.size(); i++) {
            groups.add(pairOfA[i] >= 0 ? paired(cx, la.get(i), lb.get(pairOfA[i])) : alone(cx, la.get(i), true));
        }
        for (int j = 0; j < lb.size(); j++) {
            if (!usedB[j]) {
                groups.add(alone(cx, lb.get(j), false));
            }
        }
        groups.removeIf(List::isEmpty);
        groups.sort(Comparator.comparingInt((List<Pending> g) -> rank(g.getFirst().kind()))
                .thenComparing(g -> shownSide(g.getFirst()), NumberPairs::byPlace));
        List<Pending> out = new ArrayList<>();
        for (List<Pending> g : groups) {
            int base = out.size();
            for (Pending p : g) {
                out.add(new Pending(p.kind(), p.cause(), p.a(), p.b(), p.parent() < 0 ? -1 : base + p.parent()));
            }
        }
        return out;
    }

    /** A pair's items: the preferred tiers' change, then each other tier's change, removal or addition, listed under it when it exists. */
    private static List<Pending> paired(Context cx, Logical a, Logical b) {
        List<Pending> g = new ArrayList<>();
        boolean lead = changed(a.lead(), b.lead());
        if (lead) {
            g.add(new Pending(ItemKind.CHANGED, cx.causeOfPair(a.lead(), b.lead()), a.lead(), b.lead(), -1));
        }
        int parent = lead ? 0 : -1;
        Map<Integer, Side.Fact> ua = byTier(a.under()), ub = byTier(b.under());
        Set<Integer> tiers = new java.util.TreeSet<>(ua.keySet());
        tiers.addAll(ub.keySet());
        for (int t : tiers) {
            Side.Fact x = ua.get(t), y = ub.get(t);
            if (x != null && y != null) {
                if (changed(x, y)) {
                    g.add(new Pending(ItemKind.CHANGED, cx.causeOfPair(x, y), x, y, parent));
                }
            } else if (x != null) {
                g.add(new Pending(ItemKind.REMOVED, cx.causeAlone(x, true), x, null, parent));
            } else {
                g.add(new Pending(ItemKind.ADDED, cx.causeAlone(y, false), null, y, parent));
            }
        }
        return g;
    }

    /** A fact with no partner: removed (side a) or added (side b), its other tiers listed under it. */
    private static List<Pending> alone(Context cx, Logical l, boolean sideA) {
        List<Pending> g = new ArrayList<>();
        ItemKind kind = sideA ? ItemKind.REMOVED : ItemKind.ADDED;
        g.add(new Pending(kind, cx.causeAlone(l.lead(), sideA), sideA ? l.lead() : null, sideA ? null : l.lead(), -1));
        for (Side.Fact f : l.under()) {
            g.add(new Pending(kind, cx.causeAlone(f, sideA), sideA ? f : null, sideA ? null : f, 0));
        }
        return g;
    }

    private static int rank(ItemKind k) {
        return switch (k) {
            case CHANGED -> 0;
            case REMOVED -> 1;
            case ADDED -> 2;
            case MOVED -> 3;
        };
    }

    private static Side.Fact shownSide(Pending p) {
        return p.b() != null ? p.b() : p.a();
    }

    /** Facts in reading order: passage, then where the span starts, then tier and ordinal. */
    static int byPlace(Side.Fact x, Side.Fact y) {
        int c = Integer.compare(x.passage() == null ? Integer.MAX_VALUE : x.passage(), y.passage() == null ? Integer.MAX_VALUE : y.passage());
        if (c == 0) {
            c = Integer.compare(spanStart(x.spanRef()), spanStart(y.spanRef()));
        }
        if (c == 0) {
            c = Integer.compare(x.tier(), y.tier());
        }
        return c != 0 ? c : Integer.compare(x.ordinal(), y.ordinal());
    }

    /** Where a span ({@code char=start,end}, RFC 5147) starts in the Edition's text; a span of another form sorts last. */
    static int spanStart(String span) {
        if (span == null || !span.startsWith("char=")) {
            return Integer.MAX_VALUE;
        }
        int comma = span.indexOf(',');
        try {
            return Integer.parseInt(span.substring(5, comma < 0 ? span.length() : comma));
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    /** Whether two facts state something different (S16 §1): the kind, op, values, date, unit, currency or as-of date. */
    static boolean changed(Side.Fact x, Side.Fact y) {
        return !x.kind().equals(y.kind()) || !x.op().equals(y.op()) || !sameNumber(x.value(), y.value()) || !sameNumber(x.valueHi(), y.valueHi())
                || !Objects.equals(x.valueDate(), y.valueDate()) || !Objects.equals(x.unitUcum(), y.unitUcum())
                || !Objects.equals(x.currency(), y.currency()) || !Objects.equals(x.asOf(), y.asOf());
    }

    private static boolean sameNumber(BigDecimal x, BigDecimal y) {
        return x == null ? y == null : y != null && x.compareTo(y) == 0;
    }

    /** One Edition's facts as logical facts, in (tier, ordinal) order of their preferred fact. */
    private static List<Logical> logical(List<Side.Fact> facts) {
        List<Side.Fact> sorted = new ArrayList<>(facts);
        sorted.sort(Comparator.comparingInt(Side.Fact::tier).thenComparingInt(Side.Fact::ordinal));
        Map<String, List<Side.Fact>> byIdentity = new LinkedHashMap<>();
        for (Side.Fact f : sorted) {
            byIdentity.computeIfAbsent(identity(f), k -> new ArrayList<>()).add(f);
        }
        List<Logical> out = new ArrayList<>();
        for (List<Side.Fact> g : byIdentity.values()) {
            Set<Integer> tiers = new HashSet<>();
            boolean distinct = g.stream().allMatch(f -> tiers.add(f.tier()));
            if (distinct) {
                out.add(new Logical(g.getFirst(), List.copyOf(g.subList(1, g.size()))));
            } else {
                g.forEach(f -> out.add(new Logical(f, List.of())));
            }
        }
        out.sort(Comparator.comparingInt((Logical l) -> l.lead().tier()).thenComparingInt(l -> l.lead().ordinal()));
        return out;
    }

    private static boolean whole(Side.Fact f) {
        return f.subjectIri() != null && f.conceptIri() != null;
    }

    private static String identity(Side.Fact f) {
        return whole(f) ? "K\u0000" + f.subjectIri() + "\u0000" + f.conceptIri() + "\u0000" + f.kind() : "S\u0000" + f.spanRef() + "\u0000" + f.kind();
    }

    private static Map<String, List<Integer>> byKey(List<Logical> ls) {
        Map<String, List<Integer>> out = new TreeMap<>();
        for (int i = 0; i < ls.size(); i++) {
            Side.Fact f = ls.get(i).lead();
            if (whole(f)) {
                out.computeIfAbsent(identity(f), k -> new ArrayList<>()).add(i);
            }
        }
        return out;
    }

    private static Map<Integer, Side.Fact> byTier(List<Side.Fact> fs) {
        Map<Integer, Side.Fact> out = new TreeMap<>();
        fs.forEach(f -> out.put(f.tier(), f));
        return out;
    }

    private static void pair(int[] pairOfA, boolean[] usedB, int i, int j) {
        pairOfA[i] = j;
        usedB[j] = true;
    }

    /** What the pairing reads of the two sides beside the facts: passages by ordinal, their words, and the extractors of each tier. */
    private static final class Context {
        final List<Side.Passage> pa, pb;
        final TextDiff.Result text;
        final boolean textUnchanged;
        final Map<Integer, Integer> ordA = new HashMap<>(), ordB = new HashMap<>();
        final Map<Integer, List<Words.Word>> wordsA = new HashMap<>(), wordsB = new HashMap<>();
        final Map<Integer, Set<String>> extractorsA = new HashMap<>(), extractorsB = new HashMap<>();
        final int[] partnerB;

        Context(List<Side.Passage> pa, List<Side.Passage> pb, List<Side.Fact> fa, List<Side.Fact> fb, TextDiff.Result text, boolean textUnchanged) {
            this.pa = pa;
            this.pb = pb;
            this.text = text;
            this.textUnchanged = textUnchanged;
            for (int i = 0; i < pa.size(); i++) {
                ordA.put(pa.get(i).ordinal(), i);
            }
            for (int j = 0; j < pb.size(); j++) {
                ordB.put(pb.get(j).ordinal(), j);
            }
            fa.forEach(f -> extractorsA.computeIfAbsent(f.tier(), k -> new HashSet<>()).add(f.extractor()));
            fb.forEach(f -> extractorsB.computeIfAbsent(f.tier(), k -> new HashSet<>()).add(f.extractor()));
            partnerB = new int[pb.size()];
            java.util.Arrays.fill(partnerB, -1);
            for (int i = 0; i < pa.size(); i++) {
                if (text.partner()[i] >= 0) {
                    partnerB[text.partner()[i]] = i;
                }
            }
        }

        int indexA(Integer ordinal) {
            return ordinal == null ? -1 : ordA.getOrDefault(ordinal, -1);
        }

        int indexB(Integer ordinal) {
            return ordinal == null ? -1 : ordB.getOrDefault(ordinal, -1);
        }

        int wordA(int p, Side.Fact f) {
            return Words.indexAt(wordsA.computeIfAbsent(p, k -> Words.of(pa.get(k).text())), spanStart(f.spanRef()) - pa.get(p).start());
        }

        int wordB(int p, Side.Fact f) {
            return Words.indexAt(wordsB.computeIfAbsent(p, k -> Words.of(pb.get(k).text())), spanStart(f.spanRef()) - pb.get(p).start());
        }

        /** Whether passage index {@code p} of side a has the same text as its partner on side b. */
        private boolean sameTextA(int p) {
            return p >= 0 && (text.link()[p] == TextDiff.Link.EQUAL || text.link()[p] == TextDiff.Link.MOVED);
        }

        private boolean sameTextB(int q) {
            return q >= 0 && partnerB[q] >= 0 && sameTextA(partnerB[q]);
        }

        Cause causeOfPair(Side.Fact x, Side.Fact y) {
            boolean same;
            if (x.passage() == null || y.passage() == null) {
                same = textUnchanged;
            } else {
                int p = indexA(x.passage());
                same = sameTextA(p) && text.partner()[p] == indexB(y.passage());
            }
            return same && !x.extractor().equals(y.extractor()) ? Cause.EXTRACTOR : Cause.CONTENT;
        }

        Cause causeAlone(Side.Fact f, boolean sideA) {
            boolean same = f.passage() == null ? textUnchanged : sideA ? sameTextA(indexA(f.passage())) : sameTextB(indexB(f.passage()));
            Set<String> other = (sideA ? extractorsB : extractorsA).getOrDefault(f.tier(), Set.of());
            return same && !other.contains(f.extractor()) ? Cause.EXTRACTOR : Cause.CONTENT;
        }
    }
}
