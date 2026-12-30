// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.exam;

import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.librarian.LibrarianSettings;
import com.ash.suci.app.search.EmbedSettings;
import com.ash.suci.app.search.LibrarySearch;
import com.ash.suci.app.tier2.Tier2Client;
import com.ash.suci.app.tier2.Tier2Extractor;
import com.ash.suci.app.tier2.Tier2Settings;
import com.ash.suci.dock.extract.Extract;
import com.ash.suci.dock.extract.Tier1;
import com.ash.suci.eval.exam.Corpus;
import com.ash.suci.eval.exam.Exam;
import com.ash.suci.eval.exam.ExamKind;
import com.ash.suci.eval.exam.ExamReport;
import com.ash.suci.eval.exam.ExamRunner;
import com.ash.suci.eval.exam.LibrarianExam;
import com.ash.suci.eval.exam.LibrarianProvider;
import com.ash.suci.eval.exam.ProviderTier3;
import com.ash.suci.eval.exam.Subjects;
import com.ash.suci.llm.Gateway;
import com.ash.suci.llm.LlmGateway;
import com.ash.suci.llm.Prompt;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.trust.sign.SigningKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Runs one queued exam: loads the packaged exam and its corpus (every file checked against the lock), picks the subject (the node's Tier 1
 * rule pack, its Tier 2 worker, the local model provider whose digest is the card's model (Tier 3 or the Librarian), or search over the exam Library), runs it,
 * signs the report with the node's Edition signer and finishes the run. Anything that stops it finishing is an ERROR with one sentence.
 */
@Component
public class ExamService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SPAN = Pattern.compile("char=(\\d+),(\\d+)");

    private final ExamRuns runs;
    private final ExamSettings settings;
    private final ExamLibrary library;
    private final Tier1 tier1;
    private final ObjectProvider<Tier2Client> tier2;
    private final Tier2Settings tier2Settings;
    private final Gateway gateway;
    private final LibrarySearch search;
    private final SigningKey signer;
    private final LibrarianSettings librarian;
    private final PgAudit audit;
    private final EmbedSettings embed;

    public ExamService(ExamRuns runs, ExamSettings settings, ExamLibrary library, Tier1 tier1, ObjectProvider<Tier2Client> tier2, Tier2Settings tier2Settings,
            Gateway gateway, LibrarySearch search, SigningKey signer, PgAudit audit,
            EmbedSettings embed, LibrarianSettings librarian) {
        this.embed = embed;
        this.runs = runs;
        this.settings = settings;
        this.library = library;
        this.tier1 = tier1;
        this.tier2 = tier2;
        this.tier2Settings = tier2Settings;
        this.gateway = gateway;
        this.search = search;
        this.signer = signer;
        this.audit = audit;
        this.librarian = librarian;
    }

    /** Runs a claimed run to its end; never throws. */
    public void run(ExamRuns.Claim claim, String node) {
        ExamRuns.Run run = runs.find(claim.runId()).orElse(null);
        if (run == null || !runs.start(claim)) {
            return;
        }
        try {
            Corpus.Source src = Corpus.Source.classpath();
            Exam exam = Exam.load(src, run.examId());
            Corpus corpus = Corpus.open(src, exam.corpusLock());
            if (!exam.sha256().equals(run.examSha256()) || !corpus.sha256().equals(run.corpusSha256())) {
                throw new IllegalStateException("The exam or its corpus changed since the run was queued; queue it again.");
            }
            corpus.verify();
            ExamRunner.Context ctx = new ExamRunner.Context(run.runId().toString(), run.cardId() == null ? null : run.cardId().toString(), run.cardSha256(),
                    settings.workers(), null);
            ExamRunner.Outcome o = switch (exam.kind()) {
                case T1_EXTRACT -> ExamRunner.spans(exam, corpus, tier1(), ctx);
                case T2_EXTRACT -> ExamRunner.spans(exam, corpus, tier2(), ctx);
                case T3_EXTRACT -> ExamRunner.tier3(exam, corpus, tier3(run), new ExamRunner.Context(ctx.runId(), ctx.cardId(), ctx.cardSha256(), 1, null));
                case ANSWER -> LibrarianExam.run(exam, corpus, librarian(run), ctx, cardLanguages(run.cardId()), null);
                case SEARCH, LEAKAGE -> {
                    library.prepare(corpus);
                    library.checkReaders();
                    yield ExamRunner.search(exam, corpus, searcher(), ctx);
                }
            };
            ExamReport report = ExamReport.of(o.body());
            ExamReport.Signed s = report.sign(signer);
            runs.finish(claim, node, o.passed(), report.canonical(), report.markdown(), report.sha256(), s.signature(), s.keyId());
            audit.record(run.startedBy(), "exam.run.finish", run.examId() + " " + run.runId() + " " + (o.passed() ? "PASSED" : "FAILED"), "ALLOWED", false);
        } catch (Exception | LinkageError e) {
            String sentence = e instanceof SuciException || e instanceof IllegalStateException || e instanceof IllegalArgumentException ? e.getMessage()
                    : "The exam could not finish: " + e.getClass().getSimpleName() + ".";
            runs.error(claim, sentence);
            audit.record(run.startedBy(), "exam.run.finish", run.examId() + " " + run.runId() + " ERROR", "FAILED", false);
        }
    }

    private Subjects.SpanExtractor tier1() {
        return tier1Subject(tier1);
    }

    /** The node's Tier 1 rule pack as an exam subject (also the R2 gate's determinism check, which runs it without a server). */
    public static Subjects.SpanExtractor tier1Subject(Tier1 tier1) {
        return new Subjects.SpanExtractor() {
            @Override
            public List<Subjects.Span> extract(String file, String text) {
                List<Subjects.Span> out = new ArrayList<>();
                for (Extract e : tier1.extract(text).extracts()) {
                    out.add(new Subjects.Span(e.kind().name() + ":" + e.label(), e.start(), e.end()));
                }
                return out;
            }

            @Override
            public String describe() {
                return "Tier 1 rule pack tier1/" + Tier1.VERSION + " (" + tier1.dictionarySize() + " dictionary terms)";
            }
        };
    }

    private Subjects.SpanExtractor tier2() {
        Tier2Client client = tier2.getIfAvailable();
        if (client == null) {
            throw new IllegalStateException("Tier 2 is not configured on this node, so its exam cannot run.");
        }
        return tier2Subject(client, tier2Settings);
    }

    /** A Tier 2 worker as an exam subject (also the R2 gate's determinism check, which runs it without a server). */
    public static Subjects.SpanExtractor tier2Subject(Tier2Client client, Tier2Settings tier2Settings) {
        Tier2Extractor x = new Tier2Extractor(client, tier2Settings);
        return new Subjects.SpanExtractor() {
            @Override
            public List<Subjects.Span> extract(String file, String text) {
                List<Subjects.Span> out = new ArrayList<>();
                UUID id = UUID.nameUUIDFromBytes(file.getBytes(StandardCharsets.UTF_8));
                for (var row : x.extract(text, id, "urn:suci:exam:" + id).rows()) {
                    Matcher m = SPAN.matcher(row.spanRef() == null ? "" : row.spanRef());
                    if (m.matches()) {
                        out.add(new Subjects.Span(row.kind() + ":" + row.label(), Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))));
                    }
                }
                return out;
            }

            @Override
            public String describe() {
                return "Tier 2 worker at " + tier2Settings.endpoint() + " (labels " + tier2Settings.labels() + ", threshold " + tier2Settings.threshold() + ")";
            }
        };
    }

    private Subjects.Tier3Reader tier3(ExamRuns.Run run) {
        Gateway.Route r = localRoute(run);
        return ProviderTier3.of(r.resilient(), r.config().maxTokens());
    }

    /** The same provider asked as the Librarian asks it (S14). */
    private Subjects.AnswerReader librarian(ExamRuns.Run run) {
        Gateway.Route r = localRoute(run);
        Prompt installed = gateway.prompts().newest(Prompt.ANSWER)
                .orElseThrow(() -> new IllegalStateException("The Librarian's prompt is not installed on this node, so its exam cannot run."));
        return LibrarianProvider.of(r.resilient(), installed, Math.min(librarian.answerTokens(), r.config().maxTokens()));
    }

    /** The local provider serving the card's model (by digest), or the first local provider when the run tests no card. */
    private Gateway.Route localRoute(ExamRuns.Run run) {
        String want = run.cardId() == null ? null : cardModel(run.cardId());
        for (Gateway.Route r : gateway.routes()) {
            if (r.info().residency() == LlmGateway.Residency.LOCAL && (want == null || want.equals(r.info().modelDigest()))) {
                return r;
            }
        }
        throw new IllegalStateException(want == null ? "No local Tier 3 provider is configured on this node, so the exam cannot run."
                : "No local Tier 3 provider on this node serves the model the card names, so the exam cannot run.");
    }

    /** The languages the card claims; null when the run tests no card. */
    private List<String> cardLanguages(UUID card) {
        return card == null ? null : runs.tx(c -> {
            try (var ps = c.prepareStatement("SELECT languages FROM model_cards WHERE model_card_id = ?")) {
                ps.setObject(1, card);
                try (var rs = ps.executeQuery()) {
                    return rs.next() && rs.getArray(1) != null ? List.of((String[]) rs.getArray(1).getArray()) : null;
                }
            }
        });
    }

    private String cardModel(UUID card) {
        return runs.tx(c -> {
            try (var ps = c.prepareStatement("SELECT model_sha256 FROM model_cards WHERE model_card_id = ?")) {
                ps.setObject(1, card);
                try (var rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        });
    }

    private Subjects.Searcher searcher() {
        String root = library.root().toString();
        String embedding = embed.inServer() ? "in-server" : embed.worker() ? "worker" : "off";
        return new Subjects.Searcher() {
            private int asked, byMeaning;
            private String model;

            @Override
            public Map<String, Object> facts() {
                Map<String, Object> m = new java.util.TreeMap<>();
                m.put("embedding", embedding);
                m.put("model", model == null ? "none" : model);
                m.put("questions", asked);
                m.put("byMeaning", byMeaning);
                return m;
            }

            @Override
            public Subjects.Hits search(Subjects.Reader reader, String query, String under, Instant validAt, int k) {
                ObjectNode body = JSON.createObjectNode();
                body.put("query", query);
                body.put("limit", Math.min(k, LibrarySearch.MAX_LIMIT));
                if (under != null) {
                    String[] p = under.split("/");
                    body.put("under", p.length == 1 ? "ou=" + p[0] + "," + root : "ou=" + p[1] + ",ou=" + p[0] + "," + root);
                }
                if (validAt != null) {
                    body.put("validAt", validAt.toString());
                }
                Map<String, Object> answer;
                try {
                    answer = search.search(reader == Subjects.Reader.EXAM ? settings.principal() : settings.blind(), body, "EXAM");
                } catch (SuciException e) {
                    if (e.errorCode().httpStatus() == 404 || e.errorCode().httpStatus() == 403) {
                        return new Subjects.Hits(List.of(), false);       // nothing there for this reader
                    }
                    throw e;
                }
                if (reader == Subjects.Reader.EXAM) {
                    asked++;
                    if (answer.get("embedModel") != null) {
                        byMeaning++;
                        model = String.valueOf(answer.get("embedModel"));
                    }
                }
                Set<String> docs = new LinkedHashSet<>();
                List<?> hits = (List<?>) answer.get("hits");
                for (Object h : hits) {
                    String d = Corpus.document(String.valueOf(((Map<?, ?>) h).get("volume")), root);
                    if (d != null) {
                        docs.add(d);
                    }
                }
                return new Subjects.Hits(List.copyOf(docs), !hits.isEmpty());
            }

            @Override
            public String describe() {
                return "Search over " + root + " as " + settings.principal() + ", and as " + settings.blind() + " who must see nothing";
            }
        };
    }

    static JsonNode parse(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException("The report is not JSON.");
        }
    }
}
