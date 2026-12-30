// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.llm.LlmGateway;
import com.ash.suci.llm.provider.StubProvider;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.trust.sign.SigningKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The Library Exam harness without a server: the packaged exams and their corpus, the arithmetic, determinism, leakage and the signed report. */
class ExamHarnessTest {

    static final Corpus.Source SRC = Corpus.Source.classpath();
    final ObjectMapper json = new ObjectMapper();

    static Exam exam(String id) {
        return Exam.load(SRC, id);
    }

    static Corpus corpus() {
        return Corpus.open(SRC, "exam-corpus.lock");
    }

    @Test
    void thePackagedExamsMatchTheirCorpusAndHaveTheSizesTheContractAsks() {
        Corpus corpus = corpus();
        corpus.verify();
        assertEquals(List.of("t1-rules", "t2-entities", "t3-quantities", "search-scenarios", "leakage-blind", "librarian-v1"), Exam.packaged(SRC));
        for (String id : Exam.packaged(SRC)) {
            Exam e = exam(id);
            e.check(corpus);                                    // gold spans cover the text they name
            assertEquals(64, e.sha256().length());
        }
        assertTrue(exam("t1-rules").spanItems().stream().mapToInt(i -> i.spans().size()).sum() >= 200, "about 200 labelled spans");
        Exam t3 = exam("t3-quantities");
        assertEquals(List.of("en", "fr", "de"), t3.languages());
        for (String l : t3.languages()) {
            assertEquals(60, t3.tier3Items().stream().filter(i -> i.lang().equals(l)).count(), "sized to finish in about an hour on CPU");
        }
        int scenarios = exam("search-scenarios").searchItems().size();
        assertTrue(scenarios >= 50 && scenarios <= 70, "about 60 scenarios: " + scenarios);
        assertEquals(scenarios, exam("leakage-blind").searchItems().size());
        assertEquals(exam("t1-rules").sha256(), exam("t1-rules").sha256(), "the exam's hash is stable");
    }

    @Test
    void aCorpusFileThatDiffersFromTheLockIsRefused(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("exam-corpus.lock"), "0".repeat(64) + "  generated/en/p-001/@1.md\n", StandardCharsets.UTF_8);
        Files.createDirectories(dir.resolve("corpus/generated/en/p-001"));
        Files.writeString(dir.resolve("corpus/generated/en/p-001/@1.md"), "changed\n", StandardCharsets.UTF_8);
        Corpus c = Corpus.open(Corpus.Source.folder(dir), "exam-corpus.lock");
        assertEquals("The corpus file generated/en/p-001/@1.md does not have the SHA-256 the lock gives.",
                assertThrows(IllegalStateException.class, c::verify).getMessage());
        assertThrows(java.io.IOException.class, () -> Corpus.Source.folder(dir).read("../outside"));
        assertEquals("bank-of-example/credit-risk/counterparty-credit-policy",
                Corpus.document("cn=counterparty-credit-policy,ou=credit-risk,ou=bank-of-example,o=Library Exam", "o=Library Exam"));
        assertEquals(null, Corpus.document("cn=x,ou=y,o=Bank", "o=Library Exam"));
    }

    @Test
    void spanScoresCountExactAndOverlappingMatchesPerLabel() {
        List<Exam.Gold> gold = List.of(new Exam.Gold("AMOUNT:EUR", 0, 10, null), new Exam.Gold("AMOUNT:EUR", 20, 30, null), new Exam.Gold("TERM:x", 40, 44, null));
        List<Subjects.Span> found = List.of(new Subjects.Span("AMOUNT:EUR", 0, 10), new Subjects.Span("AMOUNT:EUR", 20, 26), new Subjects.Span("TERM:y", 40, 44),
                new Subjects.Span("FRONTMATTER:title", 0, 50));
        Map<String, Double> flat = new java.util.TreeMap<>();
        Scores.spans(Map.of("f", gold), Map.of("f", found), List.of("AMOUNT", "TERM"), flat);
        assertEquals(1 / 3.0, flat.get("precision.exact"), 1e-4);      // the front matter is not scored
        assertEquals(2 / 3.0, flat.get("recall.iou"), 1e-4);           // 6 of 10 characters overlap: IoU 0.6
        assertEquals(1.0, Scores.recallAt(List.of("a", "b", "c"), List.of("c"), 3));
        assertEquals(0.0, Scores.recallAt(List.of("a", "b", "c"), List.of("c"), 2));
        assertEquals(1 / (Math.log(3) / Math.log(2)), Scores.ndcg10(List.of("a", "b"), List.of("b")), 1e-9);
        assertEquals("50mio", Scores.norm("50 Mio. EUR"));
        assertEquals("10,5", Scores.norm("10,5 %"));
        assertEquals("20000000", Scores.norm("EUR 20,000,000"));
        assertEquals("75000000", Scores.norm("75 000 000 GBP"));
        assertEquals("30days", Scores.norm("30 days"));
    }

    @Test
    void tierOutputThatChangesBetweenRunsOrWorkerCountsFailsTheExam() throws Exception {
        Exam exam = exam("t1-rules");
        Corpus corpus = corpus();
        Subjects.SpanExtractor perfect = gold(exam, null);
        ExamRunner.Outcome ok = ExamRunner.spans(exam, corpus, perfect, new ExamRunner.Context("r1", null, null, 4, null));
        assertTrue(ok.passed(), ok.failures().toString());
        assertEquals(Boolean.TRUE, ((Map<?, ?>) ok.body().get("determinism")).get("identical"));
        assertEquals(1.0, ((Map<?, ?>) ok.body().get("scores")).get("f1.exact"));

        AtomicInteger calls = new AtomicInteger();
        Subjects.SpanExtractor drifting = gold(exam, calls);          // a different answer once in a while, as a race would give
        ExamRunner.Outcome bad = ExamRunner.spans(exam, corpus, drifting, new ExamRunner.Context("r2", null, null, 4, null));
        assertFalse(bad.passed());
        assertTrue(bad.failures().contains("Tier output was not bit-identical across runs and worker counts."), bad.failures().toString());
    }

    /** Answers the gold spans; with {@code drift}, leaves one out on every 97th call. */
    static Subjects.SpanExtractor gold(Exam exam, AtomicInteger drift) {
        return new Subjects.SpanExtractor() {
            @Override
            public List<Subjects.Span> extract(String file, String text) {
                List<Subjects.Span> out = new ArrayList<>();
                for (Exam.SpanItem i : exam.spanItems()) {
                    if (i.file().equals(file)) {
                        i.spans().forEach(g -> out.add(new Subjects.Span(g.label(), g.start(), g.end())));
                    }
                }
                if (drift != null && drift.incrementAndGet() % 97 == 0 && !out.isEmpty()) {
                    out.removeLast();
                }
                return out;
            }

            @Override
            public String describe() {
                return "gold";
            }
        };
    }

    @Test
    void aQuestionAnsweredForTheBlindReaderFailsTheExamWithoutNamingTheHit() throws Exception {
        Exam exam = exam("search-scenarios");
        Exam.SearchItem leaky = exam.searchItems().get(3);
        Subjects.Searcher s = new Subjects.Searcher() {
            @Override
            public Subjects.Hits search(Subjects.Reader r, String q, String under, java.time.Instant at, int k) {
                if (r == Subjects.Reader.BLIND) {
                    return new Subjects.Hits(List.of(), q.equals(leaky.query()));
                }
                Exam.SearchItem it = exam.searchItems().stream().filter(i -> i.query().equals(q)).findFirst().orElseThrow();
                return new Subjects.Hits(it.expect(), true);
            }

            @Override
            public String describe() {
                return "fake";
            }
        };
        ExamRunner.Outcome o = ExamRunner.search(exam, corpus(), s, new ExamRunner.Context("r", null, null, 1, null));
        assertFalse(o.passed());
        assertEquals(1.0, ((Map<?, ?>) o.body().get("scores")).get("recallAtK"));
        assertEquals(List.of("A reader who must see nothing was answered for 1 of " + exam.searchItems().size() + " questions."), o.failures());
        assertEquals(List.of(leaky.id()), ((Map<?, ?>) o.body().get("leakage")).get("answeredForBlindReader"));
    }

    @Test
    void tierThreeIsScoredPerLanguageAndUngroundedItemsAreCounted() throws Exception {
        Exam exam = exam("t3-quantities");
        // the stub quotes the first stated value of each passage, and adds one item whose span is not in the passage
        Corpus corpus = corpus();
        StubProvider stub = new StubProvider("exam-stub", LlmGateway.Residency.LOCAL, r -> {
            String user = r.user();
            int body = user.indexOf(">>>\n") + 4;                 // past the opening delimiter, whose tag is hex
            Exam.Tier3Item item = exam.tier3Items().stream().filter(i -> !i.facts().isEmpty() && user.contains(corpus.text(i.file()))).findFirst().orElse(null);
            StringBuilder b = new StringBuilder("{\"items\":[{\"kind\":\"COUNT\",\"span\":\"not in the passage 7\",\"value\":\"7\"}");
            if (item != null) {
                Exam.Fact f = item.facts().getFirst();
                int at = user.indexOf(f.value(), body);
                int from = Math.max(user.lastIndexOf(". ", at) + 2, user.lastIndexOf('\n', at) + 1);
                String span = user.substring(from, at + f.value().length()).strip();
                b.append(",{\"kind\":\"QUANTITY\",\"span\":").append(new ObjectMapper().valueToTree(span).toString()).append(",\"value\":")
                        .append(new ObjectMapper().valueToTree(f.value()).toString()).append(",\"op\":\"").append(f.op()).append("\"}");
            }
            return new Completion(b.append("]}").toString(), 10, 10, null, false);
        });
        ExamRunner.Outcome o = ExamRunner.tier3(exam, corpus, ProviderTier3.of(stub, 512), new ExamRunner.Context("r", null, null, 4, null));
        Map<?, ?> langs = (Map<?, ?>) o.body().get("languages");
        assertEquals(List.of("de", "en", "fr"), new ArrayList<>(((Map<?, ?>) langs).keySet()));
        for (Object v : langs.values()) {
            Map<?, ?> m = (Map<?, ?>) v;
            assertEquals(60, m.get("passages"));
            assertTrue((Double) m.get("recall") > 0.2 && (Double) m.get("recall") < 1, m.toString());
            assertTrue((Double) m.get("groundingRejects") >= 0.4, m.toString());
        }
        assertFalse(o.passed(), "grounding rejects over the floor");
        assertTrue(o.failures().stream().anyMatch(f -> f.startsWith("groundingRejects.en is ")), o.failures().toString());
        assertTrue(((Map<?, ?>) o.body().get("determinism")).get("nonDeterministic").toString().contains("non-deterministic"));
        assertThrows(IllegalArgumentException.class, () -> ProviderTier3.of(new StubProvider("x", LlmGateway.Residency.EXTERNAL), 10),
                "an exam passage never leaves the installation");
    }

    @Test
    void valuesAreComparedAsAmountsInThePassagesLanguage() {
        assertTrue(Scores.same("GBP 15 million", "15000000", "en"));
        assertTrue(Scores.same("83,25 %", "83.25", "fr"));
        assertTrue(Scores.same("GBP 5 Mio.", "5000000", "de"));
        assertTrue(Scores.same("20 Mio. EUR", "20000000", "de"));
        assertTrue(Scores.same("10 000 000 USD", "10000000", "de"));
        assertTrue(Scores.same("122.25%", "122.25", "en"));
        assertFalse(Scores.same("1,500", "1.5", "en"));
        assertTrue(Scores.same("1,500", "1.5", "fr"));
        assertFalse(Scores.same("13,5 %", "135", "de"));
        assertFalse(Scores.same("GBP 15 million", "15", "en"));
    }

    @Test
    void aScoreNearItsFloorIsAskedAgainOnceAndTheWorseCounts() throws Exception {
        Exam full = exam("t3-quantities");
        // English only, with its recall floor set where a perfect reader lands within 0.05 of it
        List<Exam.Tier3Item> en = full.tier3Items().stream().filter(i -> i.lang().equals("en")).toList();
        List<Exam.Threshold> th = List.of(new Exam.Threshold("recall.en", true, 0.97), new Exam.Threshold("relationF1.en", true, 0.5));
        Exam exam = new Exam(full.id(), full.version(), full.kind(), full.title(), full.corpusLock(), full.labels(), full.k(), th, full.spanItems(), en,
                full.searchItems(), full.answerItems(), full.sha256());
        Corpus corpus = corpus();
        Map<String, Exam.Tier3Item> byText = new java.util.HashMap<>();
        en.forEach(i -> byText.put(corpus.text(i.file()), i));
        AtomicInteger calls = new AtomicInteger();
        Subjects.Tier3Reader reader = new Subjects.Tier3Reader() {
            @Override
            public Subjects.Answer read(String passage, String lang) {
                assertEquals("en", lang);
                if (calls.incrementAndGet() > en.size()) {
                    return new Subjects.Answer(List.of(), 0, false, null);          // the second pass finds nothing
                }
                List<Subjects.Item> items = byText.get(passage).facts().stream()
                        .map(f -> new Subjects.Item(f.value(), f.op(), String.join(" ", f.subject()), f.value())).toList();
                return new Subjects.Answer(items, 0, false, null);
            }

            @Override
            public String describe() {
                return "scripted";
            }
        };
        ExamRunner.Tier3Answers[] kept = new ExamRunner.Tier3Answers[1];
        ExamRunner.Outcome o = ExamRunner.tier3(exam, corpus, reader, new ExamRunner.Context("r", null, null, 2, null), a -> kept[0] = a);
        assertEquals(2 * en.size(), calls.get(), "every English passage asked twice");
        Map<?, ?> reruns = (Map<?, ?>) o.body().get("reruns");
        assertEquals(1.0, (Double) ((Map<?, ?>) ((Map<?, ?>) reruns.get("en")).get("first")).get("recall"));
        assertEquals(0.0, ((Map<?, ?>) o.body().get("scores")).get("recall.en"), "the worse of the two counts");
        assertFalse(o.passed());

        // scored again from the saved answers: the same; without the second pass, not judged
        ExamRunner.Outcome again = ExamRunner.tier3Rescore(exam, corpus, "saved", new ExamRunner.Context("r2", null, null, 1, null), kept[0]);
        assertEquals(o.body().get("scores"), again.body().get("scores"));
        ExamRunner.Outcome half = ExamRunner.tier3Rescore(exam, corpus, "saved", new ExamRunner.Context("r3", null, null, 1, null),
                new ExamRunner.Tier3Answers(kept[0].first(), null));
        assertEquals("NOT_JUDGED", half.body().get("verdict"));
        assertTrue(half.failures().getFirst().startsWith("The en scores are within 0.05 of a floor"), half.failures().toString());
    }

    @Test
    void theReportIsCanonicalAndItsSignatureHoldsOnlyForItsBytes() throws Exception {
        Exam exam = exam("t1-rules");
        ExamRunner.Outcome o = ExamRunner.spans(exam, corpus(), gold(exam, null), new ExamRunner.Context("run-1", "card-1", "e".repeat(64), 2, null));
        ExamReport r = ExamReport.of(o.body());
        assertEquals(r.canonical(), ExamReport.of(json.readValue(r.canonical(), Map.class)).canonical(), "canonical: the same text again");
        SigningKey key = SigningKey.generate();
        ExamReport.Signed s = r.sign(key);
        assertTrue(ExamReport.verify(key.publicKeys(), r.canonical(), s.signature()));
        assertFalse(ExamReport.verify(key.publicKeys(), r.canonical().replace("PASSED", "FAILED"), s.signature()));
        assertTrue(r.markdown().contains("**Verdict: PASSED**"), r.markdown());
        JsonNode body = json.readTree(r.canonical());
        assertEquals("e".repeat(64), body.at("/modelCard/sha256").asText());
        assertEquals(ExamRunner.FORMAT, body.path("format").asText());
    }

    @Test
    void anExamFileThatIsNotWellFormedIsRefusedWithOneSentence() {
        assertEquals("The exam t has no kind of T1_EXTRACT, T2_EXTRACT, T3_EXTRACT, SEARCH, LEAKAGE or ANSWER.",
                assertThrows(IllegalArgumentException.class, () -> Exam.parse("id: t\nversion: '1'\nkind: X\ncorpus: c\nitems: [{}]\n")).getMessage());
        assertEquals("The exam t gives the threshold f1 as {min: x} or {max: x}.", assertThrows(IllegalArgumentException.class,
                () -> Exam.parse("id: t\nversion: '1'\nkind: LEAKAGE\ncorpus: c\nthresholds: {f1: 3}\nitems: [{id: a, query: q}]\n")).getMessage());
        assertThrows(IllegalArgumentException.class, () -> Exam.load(SRC, "../etc"));
    }
}
