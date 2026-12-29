// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.exam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.tier2.Tier2Client;
import com.ash.suci.app.tier2.Tier2Settings;
import com.ash.suci.dock.extract.Tier1;
import com.ash.suci.eval.exam.Corpus;
import com.ash.suci.eval.exam.Exam;
import com.ash.suci.eval.exam.ExamRunner;
import com.ash.suci.eval.exam.Subjects;
import com.ash.suci.eval.gate.GateParts;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * R2 gate, S12 §6 item 3: Tier 1 and Tier 2 bit-identical across two runs and two worker counts, with the exam's own determinism check
 * ({@link ExamRunner#spans} runs each subject on one worker and twice on {@code workers}; here it is asked for 4 and then 8 workers, so six
 * runs on three worker counts must hash alike). Tier 2 needs a worker: {@code SUCI_R2_TIER2_ENDPOINT} (host:port of suci-ml), with
 * {@code SUCI_R2_TIER2_LABELS} (default person,organisation) and {@code SUCI_R2_TIER2_MODEL_SHA256} (the pin, optional); without one the part
 * says Tier 2 was not run, and the gate fails the item. Writes {@code determinism.json} for the gate ({@link GateParts}).
 */
class R2GateDeterminismTest {

    static final int[] WORKERS = {4, 8};

    @Test
    void tierOneAndTierTwoAreBitIdenticalAcrossRunsAndWorkerCounts() throws Exception {
        Corpus.Source src = Corpus.Source.classpath();
        Map<String, Object> part = new LinkedHashMap<>();
        Map<String, Object> t1 = run(src, "t1-rules", ExamService.tier1Subject(Tier1.standard("", null)));
        part.put("tier1", t1);
        String endpoint = System.getenv("SUCI_R2_TIER2_ENDPOINT");
        if (endpoint == null || endpoint.isBlank()) {
            part.put("tier2", Map.of("notRun", "no Tier 2 worker was given (SUCI_R2_TIER2_ENDPOINT; the gate script's --tier2-endpoint)."));
        } else {
            Map<String, String> p = new LinkedHashMap<>();
            p.put("endpoint", endpoint.strip());
            p.put("labels", System.getenv().getOrDefault("SUCI_R2_TIER2_LABELS", "person,organisation"));
            p.put("model-sha256", System.getenv().getOrDefault("SUCI_R2_TIER2_MODEL_SHA256", ""));
            Tier2Settings s = Tier2Settings.from(k -> k.startsWith(Tier2Settings.PREFIX) ? p.get(k.substring(Tier2Settings.PREFIX.length())) : null);
            try (Tier2Client c = Tier2Client.connect(s)) {
                part.put("tier2", run(src, "t2-entities", ExamService.tier2Subject(c, s)));
            } catch (Exception e) {
                part.put("tier2", Map.of("notRun", "the Tier 2 worker at " + endpoint + " could not be used: " + e.getMessage()));
            }
        }
        GateParts.write(GateParts.dir(), "determinism", part);
        assertTrue((Boolean) t1.get("identical"), "Tier 1 output differed across runs or worker counts: " + t1);
        assertEquals(6, ((List<?>) t1.get("runs")).size());
    }

    /** The exam's determinism check at two worker counts: every run's output hash, and whether they are all the same. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> run(Corpus.Source src, String examId, Subjects.SpanExtractor subject) throws Exception {
        Exam exam = Exam.load(src, examId);
        Corpus corpus = Corpus.open(src, exam.corpusLock());
        corpus.verify();
        List<Object> runs = new ArrayList<>();
        Set<String> hashes = new HashSet<>();
        for (int w : WORKERS) {
            ExamRunner.Outcome o = ExamRunner.spans(exam, corpus, subject, new ExamRunner.Context("r2-gate-" + examId + "-" + w, null, null, w, null));
            for (Map<String, Object> r : (List<Map<String, Object>>) ((Map<String, Object>) o.body().get("determinism")).get("runs")) {
                runs.add(r);
                hashes.add((String) r.get("outputSha256"));
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("exam", examId);
        m.put("subject", subject.describe());
        m.put("runs", runs);
        m.put("identical", hashes.size() == 1);
        return m;
    }
}
