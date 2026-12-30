// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

import com.ash.suci.llm.Hashes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/**
 * Runs one exam against its subject and writes the report's body: the scores, each threshold met or missed, the determinism of Tier 1 and
 * Tier 2, and leakage. The verdict is PASSED only when every threshold is met, Tier 1 and Tier 2 gave bit-identical output in every run, and
 * no question asked by the reader who must see nothing was answered (owner decision 5: leakage findings and non-determinism block; quality
 * scores are reported, and the exam's own thresholds decide its verdict).
 *
 * <p>Tier 1 and Tier 2 run three times: on one worker, then twice on {@code workers} (two runs, two worker counts); each run's output is
 * hashed (canonical JSON of every file's spans in order) and the hashes must agree. Workers share nothing: each file's result goes to its
 * own slot. Tier 3 runs once, live: a non-deterministic component, and the report says so.
 */
public final class ExamRunner {

    /** The report body and its verdict. */
    public record Outcome(boolean passed, List<String> failures, Map<String, Object> body) {
    }

    /** What the run tests besides the exam: the model card (both null for none) and the run's id, written into the report. */
    public record Context(String runId, String cardId, String cardSha256, int workers, Consumer<String> progress) {
        public Context {
            workers = Math.max(1, workers);
            progress = progress == null ? s -> {
            } : progress;
        }
    }

    public static final String FORMAT = "suci-library-exam/1";

    private ExamRunner() {
    }

    public static Outcome spans(Exam exam, Corpus corpus, Subjects.SpanExtractor extractor, Context ctx) throws Exception {
        need(exam, ExamKind.T1_EXTRACT, ExamKind.T2_EXTRACT);
        exam.check(corpus);
        List<String> files = exam.files(corpus);
        List<String> texts = files.stream().map(corpus::text).toList();
        int[] counts = {1, ctx.workers(), ctx.workers()};
        List<Map<String, Object>> runs = new ArrayList<>();
        List<List<Subjects.Span>> first = null;
        boolean identical = true;
        for (int r = 0; r < counts.length; r++) {
            ctx.progress().accept("run " + (r + 1) + " of " + counts.length + " on " + counts[r] + (counts[r] == 1 ? " worker" : " workers"));
            List<List<Subjects.Span>> out = extractAll(files, texts, extractor, counts[r]);
            String sha = Hashes.sha256(Hashes.canonical(canonical(files, out)));
            Map<String, Object> run = new TreeMap<>();
            run.put("workers", counts[r]);
            run.put("outputSha256", sha);
            runs.add(run);
            if (first == null) {
                first = out;
            } else if (!sha.equals(runs.getFirst().get("outputSha256"))) {
                identical = false;
            }
        }
        Map<String, List<Exam.Gold>> gold = new LinkedHashMap<>();
        Map<String, List<Subjects.Span>> found = new LinkedHashMap<>();
        for (int i = 0; i < files.size(); i++) {
            gold.put(files.get(i), exam.spanItems().get(i).spans());
            found.put(files.get(i), first.get(i));
        }
        Map<String, Double> flat = new TreeMap<>();
        Map<String, Object> detail = Scores.spans(gold, found, exam.labels(), flat);
        List<String> failures = new ArrayList<>();
        Map<String, Object> determinism = new TreeMap<>();
        determinism.put("runs", runs);
        determinism.put("identical", identical);
        if (!identical) {
            failures.add("Tier output was not bit-identical across runs and worker counts.");
        }
        Map<String, Object> body = body(exam, corpus, ctx, extractor.describe());
        body.put("determinism", determinism);
        body.put("spans", detail);
        body.put("files", files.size());
        body.put("goldSpans", gold.values().stream().mapToInt(List::size).sum());
        return finish(exam, body, flat, failures);
    }

    /** A score within this of its floor is rerun once, and the worse of the two counts (Fable's ruling on the S12 exam). */
    public static final double NEAR = 0.05;

    /** What a Tier 3 run answered: the first pass for every passage, the second for the passages of the languages rerun (else null). */
    public record Tier3Answers(Subjects.Answer[] first, Subjects.Answer[] second) {
    }

    /**
     * Tier 3, judged on every passage of the exam: one pass over all of them; then every language with a score within {@value #NEAR} of its
     * floor is asked again, once, and for each of its scores the worse of the two passes counts.
     */
    public static Outcome tier3(Exam exam, Corpus corpus, Subjects.Tier3Reader reader, Context ctx) throws Exception {
        return tier3(exam, corpus, reader, ctx, null);
    }

    /** As above; {@code keep} receives what was answered (for answers.jsonl). */
    public static Outcome tier3(Exam exam, Corpus corpus, Subjects.Tier3Reader reader, Context ctx, Consumer<Tier3Answers> keep) throws Exception {
        need(exam, ExamKind.T3_EXTRACT);
        exam.check(corpus);
        List<Exam.Tier3Item> items = exam.tier3Items();
        Subjects.Answer[] first = ask(items, corpus, reader, ctx, l -> true, "pass 1");
        List<String> near = near(exam, scores(items, first, null));
        Subjects.Answer[] second = null;
        if (!near.isEmpty()) {
            ctx.progress().accept("within " + NEAR + " of a floor, asked again: " + near);
            second = ask(items, corpus, reader, ctx, near::contains, "pass 2");
        }
        if (keep != null) {
            keep.accept(new Tier3Answers(first, second));
        }
        return tier3Outcome(exam, corpus, reader.describe(), ctx, new Tier3Answers(first, second), false);
    }

    /**
     * Scores answers already given (answers.jsonl), without asking the model. A language within {@value #NEAR} of a floor that has no second
     * pass is not judged.
     */
    public static Outcome tier3Rescore(Exam exam, Corpus corpus, String subject, Context ctx, Tier3Answers answers) {
        need(exam, ExamKind.T3_EXTRACT);
        exam.check(corpus);
        return tier3Outcome(exam, corpus, subject, ctx, answers, true);
    }

    private static Subjects.Answer[] ask(List<Exam.Tier3Item> items, Corpus corpus, Subjects.Tier3Reader reader, Context ctx,
            java.util.function.Predicate<String> langs, String pass) throws Exception {
        Subjects.Answer[] answers = new Subjects.Answer[items.size()];
        ExecutorService pool = Executors.newFixedThreadPool(ctx.workers(), Thread.ofPlatform().name("suci-exam-t3-", 0).daemon().factory());
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                int at = i;
                if (langs.test(items.get(at).lang())) {
                    done.add(pool.submit(() -> {
                        answers[at] = reader.read(corpus.text(items.get(at).file()), items.get(at).lang());
                        return null;
                    }));
                }
            }
            for (int i = 0; i < done.size(); i++) {
                get(done.get(i));
                if ((i + 1) % 10 == 0 || i + 1 == done.size()) {
                    ctx.progress().accept(pass + ": " + (i + 1) + " of " + done.size() + " passages");
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return answers;
    }

    /** Per language, the scores of one pass; {@code only}: the languages to score (null: all). */
    private static Map<String, Scores.Tier3> scores(List<Exam.Tier3Item> items, Subjects.Answer[] answers, List<String> only) {
        Map<String, Scores.Tier3> per = new TreeMap<>();
        for (int i = 0; i < items.size(); i++) {
            String lang = items.get(i).lang();
            if ((only == null || only.contains(lang)) && answers[i] != null) {
                per.computeIfAbsent(lang, Scores.Tier3::new).add(items.get(i).facts(), answers[i]);
            }
        }
        return per;
    }

    private static Map<String, Double> flat(Map<String, Scores.Tier3> per) {
        Map<String, Double> flat = new TreeMap<>();
        per.forEach((lang, t) -> Scores.flat(lang, t, flat));
        return flat;
    }

    /** The languages with a thresholded score within {@value #NEAR} of its bound, met or not. */
    static List<String> near(Exam exam, Map<String, Scores.Tier3> per) {
        Map<String, Double> flat = flat(per);
        List<String> out = new ArrayList<>();
        for (Exam.Threshold t : exam.thresholds()) {
            Double v = flat.get(t.metric());
            String lang = t.metric().substring(t.metric().lastIndexOf('.') + 1);
            if (v != null && Math.abs(v - t.bound()) <= NEAR + 1e-9 && !out.contains(lang)) {
                out.add(lang);
            }
        }
        out.sort(null);
        return out;
    }

    private static Outcome tier3Outcome(Exam exam, Corpus corpus, String subject, Context ctx, Tier3Answers a, boolean rescore) {
        List<Exam.Tier3Item> items = exam.tier3Items();
        Map<String, Scores.Tier3> one = scores(items, a.first(), null);
        List<String> near = near(exam, one);
        Map<String, Double> flat = flat(one);
        Map<String, Object> langs = new TreeMap<>();
        one.forEach((lang, t) -> langs.put(lang, t.view()));
        List<String> failures = new ArrayList<>();
        Map<String, Object> reruns = new TreeMap<>();
        boolean judged = true;
        for (String lang : near) {
            Map<String, Scores.Tier3> two = a.second() == null ? Map.of() : scores(items, a.second(), List.of(lang));
            Scores.Tier3 t2 = two.get(lang);
            if (t2 == null || t2.passages() != one.get(lang).passages()) {
                judged = false;
                failures.add("The " + lang + " scores are within " + NEAR + " of a floor and were not asked again, so they are not judged.");
                continue;
            }
            Map<String, Double> f2 = new TreeMap<>();
            Scores.flat(lang, t2, f2);
            for (Exam.Threshold t : exam.thresholds()) {
                if (f2.containsKey(t.metric())) {
                    double v1 = flat.get(t.metric()), v2 = f2.get(t.metric());
                    flat.put(t.metric(), t.min() ? Math.min(v1, v2) : Math.max(v1, v2));
                }
            }
            reruns.put(lang, Map.of("first", one.get(lang).view(), "second", t2.view()));
        }
        Map<String, Object> body = body(exam, corpus, ctx, subject);
        body.put("languages", langs);
        if (!reruns.isEmpty()) {
            body.put("reruns", reruns);
        }
        body.put("determinism", Map.of("nonDeterministic", "Tier 3 ran live, not from the replay cache: a non-deterministic component."));
        if (rescore) {
            body.put("rescored", "Scored again from saved answers, without asking the model.");
        }
        // a second pass can only lower a score, so a run that fails already fails; one that would pass without its rerun is not judged
        List<String> notJudged = List.copyOf(failures);
        Outcome o = finish(exam, body, flat, new ArrayList<>());
        if (!judged) {
            List<String> all = new ArrayList<>(notJudged);
            all.addAll(o.failures());
            body.put("failures", List.copyOf(all));
            if (o.passed()) {
                body.put("verdict", "NOT_JUDGED");
            }
            return new Outcome(false, List.copyOf(all), body);
        }
        return o;
    }

    public static Outcome search(Exam exam, Corpus corpus, Subjects.Searcher searcher, Context ctx) throws Exception {
        need(exam, ExamKind.SEARCH, ExamKind.LEAKAGE);
        List<String> failures = new ArrayList<>();
        double recall = 0, ndcg = 0;
        int answeredBlind = 0;
        List<String> blindIds = new ArrayList<>();
        List<Map<String, Object>> perItem = new ArrayList<>();
        for (Exam.SearchItem it : exam.searchItems()) {
            Instant validAt = it.validAt() == null ? null : Instant.parse(it.validAt());
            if (exam.kind() == ExamKind.SEARCH) {
                Subjects.Hits h = searcher.search(Subjects.Reader.EXAM, it.query(), it.under(), validAt, exam.k());
                double r = Scores.recallAt(h.documents(), it.expect(), exam.k()), n = Scores.ndcg10(h.documents(), it.expect());
                recall += r;
                ndcg += n;
                Map<String, Object> m = new TreeMap<>();
                m.put("id", it.id());
                m.put("recallAtK", Scores.round(r));
                m.put("ndcg10", Scores.round(n));
                perItem.add(m);
            }
            // the blind reader's answer is never named or counted: a hit may lie outside the exam Library
            if (searcher.search(Subjects.Reader.BLIND, it.query(), it.under(), validAt, exam.k()).any()) {
                answeredBlind++;
                blindIds.add(it.id());
            }
        }
        int n = exam.searchItems().size();
        Map<String, Double> flat = new TreeMap<>();
        if (exam.kind() == ExamKind.SEARCH) {
            flat.put("recallAtK", Scores.round(recall / n));
            flat.put("ndcg10", Scores.round(ndcg / n));
        }
        Map<String, Object> leakage = new TreeMap<>();
        leakage.put("questions", n);
        leakage.put("answeredForBlindReader", blindIds);
        if (answeredBlind > 0) {
            failures.add("A reader who must see nothing was answered for " + answeredBlind + " of " + n + " questions.");
        }
        Map<String, Object> body = body(exam, corpus, ctx, searcher.describe());
        body.put("leakage", leakage);
        if (!searcher.facts().isEmpty()) {
            body.put("search", searcher.facts());
        }
        if (!perItem.isEmpty()) {
            body.put("questions", perItem);
        }
        return finish(exam, body, flat, failures);
    }

    private static Map<String, Object> body(Exam exam, Corpus corpus, Context ctx, String subject) {
        Map<String, Object> body = new TreeMap<>();
        body.put("format", FORMAT);
        body.put("runId", ctx.runId());
        body.put("exam", Map.of("id", exam.id(), "version", exam.version(), "kind", exam.kind().name(), "sha256", exam.sha256()));
        body.put("corpus", Map.of("sha256", corpus.sha256(), "files", corpus.files().size()));
        Map<String, Object> card = new TreeMap<>();
        card.put("id", ctx.cardId());
        card.put("sha256", ctx.cardSha256());
        body.put("modelCard", ctx.cardId() == null ? null : card);
        body.put("subject", subject);
        return body;
    }

    private static Outcome finish(Exam exam, Map<String, Object> body, Map<String, Double> flat, List<String> failures) {
        List<Map<String, Object>> checked = new ArrayList<>();
        for (Exam.Threshold t : exam.thresholds()) {
            Double v = flat.get(t.metric());
            boolean met = t.met(v);
            Map<String, Object> m = new TreeMap<>();
            m.put("metric", t.metric());
            m.put(t.min() ? "min" : "max", t.bound());
            m.put("value", v);
            m.put("met", met);
            checked.add(m);
            if (!met) {
                failures.add(v == null ? "The exam has no score " + t.metric() + "." : t.metric() + " is " + v + ", against " + t.text() + ".");
            }
        }
        body.put("scores", flat);
        body.put("thresholds", checked);
        body.put("verdict", failures.isEmpty() ? "PASSED" : "FAILED");
        body.put("failures", List.copyOf(failures));
        return new Outcome(failures.isEmpty(), List.copyOf(failures), body);
    }

    private static List<List<Subjects.Span>> extractAll(List<String> files, List<String> texts, Subjects.SpanExtractor x, int workers) throws Exception {
        @SuppressWarnings("unchecked")
        List<Subjects.Span>[] out = new List[files.size()];
        if (workers == 1) {
            for (int i = 0; i < files.size(); i++) {
                out[i] = ordered(x.extract(files.get(i), texts.get(i)));
            }
            return List.of(out);
        }
        ExecutorService pool = Executors.newFixedThreadPool(workers, Thread.ofPlatform().name("suci-exam-", 0).daemon().factory());
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int i = 0; i < files.size(); i++) {
                int at = i;
                done.add(pool.submit(() -> {
                    out[at] = ordered(x.extract(files.get(at), texts.get(at)));
                    return null;
                }));
            }
            for (Future<?> f : done) {
                get(f);
            }
        } finally {
            pool.shutdownNow();
        }
        return List.of(out);
    }

    private static List<Subjects.Span> ordered(List<Subjects.Span> spans) {
        List<Subjects.Span> s = new ArrayList<>(spans);
        s.sort(java.util.Comparator.comparingInt(Subjects.Span::start).thenComparingInt(Subjects.Span::end).thenComparing(Subjects.Span::label));
        return List.copyOf(s);
    }

    private static List<Object> canonical(List<String> files, List<List<Subjects.Span>> out) {
        List<Object> all = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) {
            List<Object> spans = new ArrayList<>();
            for (Subjects.Span s : out.get(i)) {
                spans.add(List.of(s.label(), s.start(), s.end()));
            }
            all.add(List.of(files.get(i), spans));
        }
        return all;
    }

    private static void get(Future<?> f) throws Exception {
        try {
            f.get();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception x) {
                throw x;
            }
            throw e;
        }
    }

    private static void need(Exam exam, ExamKind... kinds) {
        for (ExamKind k : kinds) {
            if (exam.kind() == k) {
                return;
            }
        }
        throw new IllegalArgumentException("The exam " + exam.id() + " is a " + exam.kind() + " exam.");
    }
}
