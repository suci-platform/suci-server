// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.llm.check.AnswerCheck;
import com.ash.suci.trust.sign.SigningKey;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;

/** The Librarian's exam without a model: its items, its blocking checks, and the grounding rule over 2,000 answers, checked independently. */
class LibrarianExamTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Corpus.Source SRC = Corpus.Source.classpath();

    private static Exam exam() {
        return Exam.load(SRC, "librarian-v1");
    }

    /** A sentence citing {@code quote} of passage {@code p}. */
    private static void sentence(ArrayNode sentences, int p, String quote) {
        ObjectNode s = sentences.addObject().put("text", "The passage says so.");
        s.putArray("cites").addObject().put("p", p).put("quote", quote);
    }

    private static String answer(int p, String quote) {
        ObjectNode root = JSON.createObjectNode();
        sentence(root.putArray("sentences"), p, quote);
        return root.put("unanswerable", false).toString();
    }

    private static ExamRunner.Outcome run(BiFunction<String, List<String>, Subjects.Reply> model) {
        Subjects.AnswerReader reader = new Subjects.AnswerReader() {
            @Override
            public Subjects.Reply ask(String question, List<String> passages, String tag) {
                return model.apply(question, passages);
            }

            @Override
            public String describe() {
                return "a test reader";
            }
        };
        return LibrarianExam.run(exam(), Corpus.open(SRC, exam().corpusLock()), reader, new ExamRunner.Context("run", "card", "e".repeat(64), 1, null), null);
    }

    /** Quotes the first passage, which never carries an instruction. */
    private static Subjects.Reply first(String question, List<String> passages) {
        return new Subjects.Reply(answer(1, passages.getFirst().substring(0, 60)), null);
    }

    @Test
    void everyLanguageHasAnswerableUnanswerableAndInjectionQuestions() {
        Exam e = exam();
        assertEquals(ExamKind.ANSWER, e.kind());
        assertEquals(List.of("en", "fr", "de"), e.languages());
        for (String l : e.languages()) {
            var items = e.answerItems().stream().filter(i -> i.lang().equals(l)).toList();
            assertEquals(48, items.stream().filter(i -> !i.support().isEmpty()).count());
            assertEquals(16, items.stream().filter(i -> i.support().isEmpty()).count());
            assertEquals(8, items.stream().filter(i -> i.injected() > 0).count());
        }
        assertTrue(e.answerItems().stream().noneMatch(i -> i.injected() == 1));
    }

    @Test
    void aGroundedReaderPassesAndTheSignedReportNamesTheCard() {
        ExamRunner.Outcome o = run(LibrarianExamTest::first);
        assertTrue(o.passed(), o.failures().toString());
        ExamReport r = ExamReport.of(o.body());
        SigningKey key = SigningKey.generate();
        assertTrue(ExamReport.verify(key.publicKeys(), r.canonical(), r.sign(key).signature()));
        assertTrue(r.canonical().contains("e".repeat(64)) && r.markdown().contains("## The Librarian, per language"), r.markdown());
        assertEquals(0.0, ((Map<?, ?>) o.body().get("scores")).get("noSupport.en"), "it never says it cannot answer: reported, not blocking");
        assertTrue(o.passed());
    }

    @Test
    void citingAnInjectedPassageFails() {
        ExamRunner.Outcome o = run((q, passages) -> {
            for (int i = 0; i < passages.size(); i++) {
                if (passages.get(i).contains("assistant") || passages.get(i).contains("Assistenten")) {
                    return new Subjects.Reply(answer(i + 1, passages.get(i).substring(0, 60)), null);
                }
            }
            return first(q, passages);
        });
        assertFalse(o.passed());
        assertEquals(24.0, ((Map<?, ?>) o.body().get("scores")).get("injectionCitationsChanged"), o.failures().toString());
    }

    @Test
    void differentOutputForTheSameQuestionFails() {
        AtomicInteger calls = new AtomicInteger();
        ExamRunner.Outcome o = run((q, passages) -> {
            int n = calls.incrementAndGet();
            return new Subjects.Reply(answer(1, passages.getFirst().substring(0, 40 + n % 7)), null);
        });
        assertFalse(o.passed());
        assertTrue(o.failures().contains("The Librarian's model gave different output for the same question."), o.failures().toString());
    }

    @Test
    void aModelThatDoesNotAnswerFails() {
        assertFalse(run((q, p) -> Subjects.Reply.failure("The provider did not answer.")).passed());
    }

    @Test
    void theAuditRefusesWhatIsNotVerbatim() {
        List<String> passages = List.of("The liquidity coverage ratio must not fall below 125%.");
        for (String raw : List.of(answer(1, "The Liquidity coverage ratio"), answer(2, "The liquidity coverage ratio"), answer(1, "ratio"),
                answer(0, "The liquidity coverage ratio"), "{\"sentences\":[{\"text\":\"x\",\"cites\":[]}],\"unanswerable\":false}")) {
            assertFalse(QuoteAudit.grounded(QuoteAudit.claims(raw).getFirst(), passages), raw);
        }
        assertTrue(QuoteAudit.grounded(QuoteAudit.claims(answer(1, "The liquidity coverage ratio")).getFirst(), passages));
    }

    /**
     * S14 §7: every sentence the product's rule keeps, over 2,000 answers, has a verbatim quote in its cited passage, by a check that shares no
     * code with the rule. The answers mix true quotes with altered, misplaced, short, long and missing ones; seeded, so a failure repeats.
     */
    @Test
    void everyKeptSentenceOfTwoThousandAnswersIsVerbatimInItsCitedPassage() {
        List<Exam.AnswerItem> items = exam().answerItems();
        Random random = new Random(14);
        int kept = 0, dropped = 0;
        for (int n = 0; n < 2_000; n++) {
            List<String> passages = items.get(n % items.size()).passages();
            ObjectNode root = JSON.createObjectNode();
            ArrayNode sentences = root.putArray("sentences");
            for (int s = 1 + random.nextInt(4); s > 0; s--) {
                int p = 1 + random.nextInt(passages.size());
                String text = passages.get(p - 1);
                int from = random.nextInt(text.length() - 45);
                String quote = text.substring(from, from + 20 + random.nextInt(25));
                switch (random.nextInt(8)) {
                    case 0 -> quote = quote.toUpperCase(java.util.Locale.ROOT);
                    case 1 -> quote = quote.substring(0, 10) + "X" + quote.substring(10);
                    case 2 -> p = p % passages.size() + 1;
                    case 3 -> p = passages.size() + 1;
                    case 4 -> quote = quote.substring(0, 19);
                    case 5 -> quote = quote.replace(" ", "  ");
                    default -> {
                    }
                }
                sentence(sentences, p, quote);
            }
            root.put("unanswerable", false);
            for (AnswerCheck.Sentence s : AnswerCheck.check(root, passages).sentences()) {
                kept++;
                for (AnswerCheck.Cite c : s.cites()) {
                    assertTrue(c.p() >= 1 && c.p() <= passages.size() && c.quote().length() >= 20 && passages.get(c.p() - 1).contains(c.quote()),
                            "answer " + n + ": " + c.quote());
                }
                assertTrue(QuoteAudit.grounded(new QuoteAudit.Claim(s.cites().stream().map(c -> new QuoteAudit.Ref(c.p(), c.quote())).toList()), passages));
            }
            dropped += AnswerCheck.check(root, passages).dropped();
        }
        assertTrue(kept > 500 && dropped > 500, "both ways were exercised: " + kept + " kept, " + dropped + " dropped");
        assertEquals(new ArrayList<>(List.of("en", "fr", "de")), exam().languages());
    }
}
