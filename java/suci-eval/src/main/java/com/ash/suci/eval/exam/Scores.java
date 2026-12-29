// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** The exam's arithmetic: span precision, recall and F1 (exact, and IoU at least 0.5), recall@k and nDCG@10, and Tier 3's per-language scores. */
public final class Scores {

    private Scores() {
    }

    public static final double IOU = 0.5;

    /** True and false positives and false negatives. */
    public static final class Counts {
        int tp, fp, fn;

        void add(Counts o) {
            tp += o.tp;
            fp += o.fp;
            fn += o.fn;
        }

        public double precision() {
            return tp + fp == 0 ? 1.0 : (double) tp / (tp + fp);
        }

        public double recall() {
            return tp + fn == 0 ? 1.0 : (double) tp / (tp + fn);
        }

        public double f1() {
            double p = precision(), r = recall();
            return p + r == 0 ? 0 : 2 * p * r / (p + r);
        }

        Map<String, Object> view() {
            Map<String, Object> m = new TreeMap<>();
            m.put("tp", tp);
            m.put("fp", fp);
            m.put("fn", fn);
            m.put("precision", round(precision()));
            m.put("recall", round(recall()));
            m.put("f1", round(f1()));
            return m;
        }
    }

    public static double round(double v) {
        return Math.round(v * 10_000d) / 10_000d;
    }

    static double iou(int s1, int e1, int s2, int e2) {
        int inter = Math.max(0, Math.min(e1, e2) - Math.max(s1, s2));
        int union = Math.max(e1, e2) - Math.min(s1, s2);
        return union == 0 ? 0 : (double) inter / union;
    }

    /**
     * Span scores over every file: per label and in total ({@code precision.exact}, {@code f1.iou} and the rest). Predicted spans whose kind
     * (the label before its first ':') is not in {@code kinds} are not scored; an empty {@code kinds} scores all.
     */
    public static Map<String, Object> spans(Map<String, List<Exam.Gold>> gold, Map<String, List<Subjects.Span>> found, List<String> kinds, Map<String, Double> flat) {
        Map<String, Counts> exact = new TreeMap<>(), loose = new TreeMap<>();
        for (Map.Entry<String, List<Exam.Gold>> f : gold.entrySet()) {
            List<Subjects.Span> pred = found.getOrDefault(f.getKey(), List.of()).stream().filter(s -> kinds.isEmpty() || kinds.contains(kind(s.label()))).toList();
            match(f.getValue(), pred, false, exact);
            match(f.getValue(), pred, true, loose);
        }
        Counts te = new Counts(), tl = new Counts();
        exact.values().forEach(te::add);
        loose.values().forEach(tl::add);
        flat.put("precision.exact", round(te.precision()));
        flat.put("recall.exact", round(te.recall()));
        flat.put("f1.exact", round(te.f1()));
        flat.put("precision.iou", round(tl.precision()));
        flat.put("recall.iou", round(tl.recall()));
        flat.put("f1.iou", round(tl.f1()));
        Map<String, Object> perLabel = new TreeMap<>();
        for (String label : exact.keySet()) {
            Map<String, Object> m = new TreeMap<>();
            m.put("exact", exact.get(label).view());
            m.put("iou", loose.get(label).view());
            perLabel.put(label, m);
        }
        Map<String, Object> out = new TreeMap<>();
        out.put("total", Map.of("exact", te.view(), "iou", tl.view()));
        out.put("perLabel", perLabel);
        return out;
    }

    private static String kind(String label) {
        int i = label.indexOf(':');
        return i < 0 ? label : label.substring(0, i);
    }

    /** One file: each gold span matched to at most one found span of its label (exactly, or the best IoU of at least 0.5). */
    private static void match(List<Exam.Gold> gold, List<Subjects.Span> pred, boolean byIou, Map<String, Counts> per) {
        boolean[] used = new boolean[pred.size()];
        for (Exam.Gold g : gold) {
            int best = -1;
            double bestScore = 0;
            for (int i = 0; i < pred.size(); i++) {
                Subjects.Span p = pred.get(i);
                if (used[i] || !p.label().equals(g.label())) {
                    continue;
                }
                double score = byIou ? iou(g.start(), g.end(), p.start(), p.end()) : p.start() == g.start() && p.end() == g.end() ? 1 : 0;
                if (score > bestScore && (byIou ? score >= IOU : score == 1)) {
                    best = i;
                    bestScore = score;
                }
            }
            Counts c = per.computeIfAbsent(g.label(), k -> new Counts());
            if (best >= 0) {
                used[best] = true;
                c.tp++;
            } else {
                c.fn++;
            }
        }
        for (int i = 0; i < pred.size(); i++) {
            if (!used[i]) {
                per.computeIfAbsent(pred.get(i).label(), k -> new Counts()).fp++;
            }
        }
    }

    /** Recall@k of one question: the share of the expected documents among the first k answered. */
    public static double recallAt(List<String> ranked, List<String> expected, int k) {
        Set<String> top = new HashSet<>(ranked.subList(0, Math.min(k, ranked.size())));
        return expected.isEmpty() ? 1 : (double) expected.stream().filter(top::contains).count() / expected.size();
    }

    /** nDCG@10 with binary relevance (an expected document is relevant once, at its first place). */
    public static double ndcg10(List<String> ranked, List<String> expected) {
        Set<String> want = new HashSet<>(expected), seen = new HashSet<>();
        double dcg = 0;
        for (int i = 0; i < Math.min(10, ranked.size()); i++) {
            if (want.contains(ranked.get(i)) && seen.add(ranked.get(i))) {
                dcg += 1 / log2(i + 2);
            }
        }
        double ideal = 0;
        for (int i = 0; i < Math.min(10, want.size()); i++) {
            ideal += 1 / log2(i + 2);
        }
        return ideal == 0 ? 1 : dcg / ideal;
    }

    private static double log2(int x) {
        return Math.log(x) / Math.log(2);
    }

    // ------------------------------------------------------------------------------------------------------------------------- Tier 3

    private static final Pattern CURRENCY = Pattern.compile("(?i)\\b(eur|usd|cad|gbp|chf|jpy)\\b|[€$£]");
    private static final Pattern SPACES = Pattern.compile("[\\s\\u00a0\\u202f]+");
    private static final Pattern THOUSANDS = Pattern.compile("(?<=\\d)[,.\\s\\u00a0\\u202f](?=\\d{3}(\\D|$))");

    /**
     * A value as compared: lower case, without currency codes or symbols, the percent sign, thousands separators, spaces or a closing full
     * stop. A scale or a unit stays ({@code 50 Mio.} is not {@code 50}; {@code 30 days} is not {@code 30}).
     */
    /**
     * A value matches its gold: the same text once normalised ({@link #norm}), or the same amount, each read in the passage's language
     * with any currency, percent sign or scale word ({@code GBP 15 million} is {@code 15000000}, {@code 83,25 %} of a French passage is
     * {@code 83.25}).
     */
    static boolean same(String gold, String got, String lang) {
        if (norm(gold).equals(norm(got))) {
            return true;
        }
        java.math.BigDecimal g = com.ash.suci.llm.check.OutputCheck.amount(gold, lang), a = com.ash.suci.llm.check.OutputCheck.amount(got, lang);
        return g != null && a != null && g.compareTo(a) == 0;
    }

    static String norm(String v) {
        if (v == null) {
            return "";
        }
        String s = Normalizer.normalize(v, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        s = CURRENCY.matcher(s).replaceAll("").replace("%", "").strip();
        s = THOUSANDS.matcher(s).replaceAll("");
        s = SPACES.matcher(s).replaceAll("");
        while (s.endsWith(".") || s.endsWith(",")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** A comparison the model gave; the prompt does not ask for one, so a missing comparison is not counted against the relation. */
    static String op(String op) {
        return op == null || op.isBlank() ? "=" : op.strip();
    }

    /** Tier 3 counts for one language, summed over its passages. */
    public static final class Tier3 {

        private final String lang;

        /** Scores of one language's passages: numbers are compared as numbers, read the way the language writes them. */
        public Tier3(String lang) {
            this.lang = lang;
        }

        public Tier3() {
            this(null);
        }

        private boolean same(String gold, String got) {
            return Scores.same(gold, got, lang);
        }

        int gold, recalled, kept, dropped, invalid, failed, passages, relTp, relFp, relFn;

        /** Scores one passage's answer against its gold quantities. */
        public void add(List<Exam.Fact> facts, Subjects.Answer a) {
            passages++;
            gold += facts.size();
            if (a.failed() != null) {
                failed++;
            }
            if (a.invalid()) {
                invalid++;
            }
            kept += a.items().size();
            dropped += a.dropped();
            boolean[] valueUsed = new boolean[a.items().size()], relUsed = new boolean[a.items().size()];
            for (Exam.Fact f : facts) {
                String v = f.value();
                for (int i = 0; i < a.items().size(); i++) {
                    if (!valueUsed[i] && same(v, a.items().get(i).value())) {
                        valueUsed[i] = true;
                        recalled++;
                        break;
                    }
                }
                boolean rel = false;
                for (int i = 0; i < a.items().size(); i++) {
                    Subjects.Item it = a.items().get(i);
                    if (!relUsed[i] && same(v, it.value()) && (it.op() == null || op(it.op()).equals(op(f.op()))) && names(it, f.subject())) {
                        relUsed[i] = true;
                        rel = true;
                        break;
                    }
                }
                if (rel) {
                    relTp++;
                } else {
                    relFn++;
                }
            }
            for (boolean u : relUsed) {
                if (!u) {
                    relFp++;
                }
            }
        }

        private static boolean names(Subjects.Item it, List<String> subject) {
            String where = ((it.concept() == null ? "" : it.concept()) + " " + (it.span() == null ? "" : it.span())).toLowerCase(Locale.ROOT);
            return subject.stream().anyMatch(s -> where.contains(s.toLowerCase(Locale.ROOT)));
        }

        public int passages() {
            return passages;
        }

        public double recall() {
            return gold == 0 ? 1 : (double) recalled / gold;
        }

        public double relationF1() {
            double p = relTp + relFp == 0 ? 1 : (double) relTp / (relTp + relFp), r = relTp + relFn == 0 ? 1 : (double) relTp / (relTp + relFn);
            return p + r == 0 ? 0 : 2 * p * r / (p + r);
        }

        public double groundingRejects() {
            return kept + dropped == 0 ? 0 : (double) dropped / (kept + dropped);
        }

        Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("passages", passages);
            m.put("quantities", gold);
            m.put("recalled", recalled);
            m.put("recall", round(recall()));
            m.put("relationF1", round(relationF1()));
            m.put("itemsKept", kept);
            m.put("itemsDropped", dropped);
            m.put("groundingRejects", round(groundingRejects()));
            m.put("invalidAnswers", invalid);
            m.put("unanswered", failed);
            return new TreeMap<>(m);
        }
    }

    /** Puts a language's Tier 3 scores into the flat metrics ({@code recall.en}, {@code relationF1.en}, {@code groundingRejects.en}). */
    static void flat(String lang, Tier3 t, Map<String, Double> flat) {
        flat.put("recall." + lang, round(t.recall()));
        flat.put("relationF1." + lang, round(t.relationF1()));
        flat.put("groundingRejects." + lang, round(t.groundingRejects()));
    }
}
