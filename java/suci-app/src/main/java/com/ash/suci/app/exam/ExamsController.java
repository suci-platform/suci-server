// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.exam;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.eval.exam.Corpus;
import com.ash.suci.eval.exam.Exam;
import com.ash.suci.eval.exam.ExamKind;
import com.ash.suci.llm.Hashes;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgEditions;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Library Exam over HTTP (S12, section 3). Starting a run needs exam.run over the installation ({@code model-validator},
 * {@code compliance-officer}); reading exams and runs needs exam.run, model.approve or audit.read. A run's state names no document. Its report
 * is all-or-nothing: it is shown only to a caller who reads the whole exam Library now, and to anyone else the report does not exist (404).
 */
@RestController
public class ExamsController {

    static final String RUN = "exam.run";

    private final ExamRuns runs;
    private final ExamLibrary library;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final PgEditions editions;

    public ExamsController(ExamRuns runs, ExamLibrary library, Authority authority, Entitlements entitlements, PgAudit audit, PgEditions editions) {
        this.runs = runs;
        this.library = library;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
        this.editions = editions;
    }

    /** @param cardId the model card under test; none for a leakage exam, or for a run that only reports scores */
    public record Start(String cardId) {
    }

    @GetMapping("/api/v1/exams")
    public Map<String, Object> exams(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        reader(p, "exams");
        Corpus.Source src = Corpus.Source.classpath();
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : Exam.packaged(src)) {
            Map<String, Object> m = Exam.load(src, id).summary();
            out.add(m);
        }
        return Map.of("exams", out);
    }

    @PostMapping("/api/v1/exams/{id}/runs")
    public ResponseEntity<Map<String, Object>> start(@PathVariable("id") String id, @RequestBody(required = false) Start body,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (!authority.holds(who, RUN, null)) {
            audit.record(who, RUN, id, "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "Running a Library Exam needs exam.run over the whole installation.");
        }
        Exam exam;
        Corpus corpus;
        try {
            exam = Exam.load(Corpus.Source.classpath(), id);
            corpus = Corpus.open(Corpus.Source.classpath(), exam.corpusLock());
        } catch (IllegalArgumentException e) {
            audit.record(who, RUN, id, "FAILED", false);
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no exam " + id + ".");
        }
        UUID card = null;
        String cardSha = null;
        String cardText = body == null ? null : body.cardId();
        if (cardText != null && !cardText.isBlank()) {
            if (exam.kind() == ExamKind.LEAKAGE) {
                audit.record(who, RUN, id, "FAILED", false);
                throw new SuciException(ErrorCode.BAD_REQUEST, "A leakage exam tests no model card.");
            }
            card = uuid(cardText);
            String[] c = card(card);
            if (c == null) {
                audit.record(who, RUN, id, "FAILED", false);
                throw new SuciException(ErrorCode.NOT_FOUND, "There is no model card " + cardText + ".");
            }
            if (!c[0].equals(exam.kind().cardKind())) {
                audit.record(who, RUN, id, "FAILED", false);
                throw new SuciException(ErrorCode.BAD_REQUEST, "The exam " + id + " tests " + exam.kind().cardKind() + " cards, and this card is " + c[0] + ".");
            }
            if (c[2].equals("RETIRED")) {
                audit.record(who, RUN, id, "FAILED", false);
                throw new SuciException(ErrorCode.CONFLICT, "The model card is RETIRED, so it is not examined again.");
            }
            cardSha = c[1];
        }
        UUID run = runs.queue(exam.id(), exam.version(), exam.kind().name(), exam.sha256(), corpus.sha256(), library.nodeId().orElse(null), card, cardSha, who);
        audit.record(who, RUN, exam.id() + " " + run, "ALLOWED", false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", run);
        out.put("exam", exam.id());
        out.put("state", "QUEUED");
        out.put("status", "/api/v1/exams/runs/" + run);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }

    @GetMapping("/api/v1/exams/runs")
    public Map<String, Object> list(@RequestParam(name = "exam", required = false) String exam, @RequestParam(name = "card", required = false) String card,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        reader(p, "runs");
        String sha = null;
        if (card != null) {
            String[] c = card(uuid(card));
            if (c == null) {
                throw new SuciException(ErrorCode.NOT_FOUND, "There is no model card " + card + ".");
            }
            sha = c[1];
        }
        return Map.of("runs", runs.recent(exam, sha, 200).stream().map(ExamsController::view).toList());
    }

    @GetMapping("/api/v1/exams/runs/{run}")
    public Map<String, Object> one(@PathVariable("run") String run, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        reader(p, run);
        return view(find(run));
    }

    @GetMapping("/api/v1/exams/runs/{run}/report")
    public Map<String, Object> report(@PathVariable("run") String runId, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = reader(p, runId);
        ExamRuns.Run run = find(runId);
        if (!library.readsWhole(who)) {
            audit.record(who, "exam.report.read", run.runId().toString(), "DENIED", false);
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no report of this run that you may read.");
        }
        if (run.report() == null) {
            throw new SuciException(ErrorCode.NOT_FOUND, "The run has no report.");
        }
        // the report is stored as JSONB; its canonical text is what was signed, and its hash must still be the one recorded
        String canonical = Hashes.canonical(run.report());
        if (!Hashes.sha256(canonical).equals(run.reportSha256())) {
            audit.record(who, "exam.report.read", run.runId().toString(), "FAILED", false);
            throw new SuciException(ErrorCode.INTEGRITY, "The stored report no longer has the SHA-256 that was signed.");
        }
        PgEditions.SigningKeyRow key = editions.signingKey(run.signingKeyId())
                .orElseThrow(() -> new SuciException(ErrorCode.INTEGRITY, "The key that signed the report is not published."));
        audit.record(who, "exam.report.read", run.runId().toString(), "ALLOWED", false);
        Map<String, Object> out = view(run);
        out.put("report", canonical);
        out.put("markdown", run.markdown());
        out.put("reportSha256", run.reportSha256());
        out.put("signature", Base64.getEncoder().encodeToString(run.signature()));
        out.put("signingKeyId", run.signingKeyId());
        out.put("algorithms", com.ash.suci.trust.sign.SigningKey.ALGORITHMS);
        out.put("mlDsaPublic", Base64.getEncoder().encodeToString(key.mlDsa()));
        out.put("ed25519Public", Base64.getEncoder().encodeToString(key.ed25519()));
        out.put("signedBy", key.nodeId());
        JsonNode parsed = ExamService.parse(canonical);
        out.put("body", parsed);
        return out;
    }

    private String reader(Principal p, String target) {
        String who = entitlements.requireUser(p);
        if (!authority.holds(who, RUN, null) && !authority.holds(who, "model.approve", null) && !authority.holds(who, "audit.read", null)) {
            audit.record(who, "exam.read", target, "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "The Library Exam needs exam.run, model.approve or audit.read over the whole installation.");
        }
        return who;
    }

    private ExamRuns.Run find(String run) {
        return runs.find(uuid(run)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "There is no exam run " + run + "."));
    }

    /** kind, card_sha256, state; null when there is no such card. */
    private String[] card(UUID id) {
        return runs.tx(c -> {
            try (var ps = c.prepareStatement("SELECT kind, card_sha256, state FROM model_cards WHERE model_card_id = ?")) {
                ps.setObject(1, id);
                try (var rs = ps.executeQuery()) {
                    return rs.next() ? new String[] {rs.getString(1), rs.getString(2), rs.getString(3)} : null;
                }
            }
        });
    }

    private static UUID uuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no such exam run or model card.");
        }
    }

    static Map<String, Object> view(ExamRuns.Run r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runId", r.runId());
        m.put("examId", r.examId());
        m.put("examVersion", r.examVersion());
        m.put("kind", r.examKind());
        m.put("examSha256", r.examSha256());
        m.put("corpusSha256", r.corpusSha256());
        m.put("cardId", r.cardId());
        m.put("cardSha256", r.cardSha256());
        m.put("state", r.state());
        m.put("startedBy", r.startedBy());
        m.put("queuedAt", instant(r.queuedAt()));
        m.put("startedAt", instant(r.startedAt()));
        m.put("finishedAt", instant(r.finishedAt()));
        m.put("error", r.error());
        return m;
    }

    private static String instant(Timestamp t) {
        return t == null ? null : t.toInstant().toString();
    }
}
