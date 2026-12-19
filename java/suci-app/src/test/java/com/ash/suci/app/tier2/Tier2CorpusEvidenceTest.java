// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.ml.v1.Passage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Sprint 9 evidence for Tier 2, against the real worker; opt-in ({@code SUCI_TEST_ML_ENDPOINT}), never part of the ordinary verify.
 * A 200-document corpus (generated from a fixed seed, nothing on disk) is read; {@code SUCI_TEST_ML_RESULTS} names a folder and
 * {@code SUCI_TEST_ML_RUN} the run's name. Each run writes {@code <run>.tsv} (document, rows, resultSha256, sliceSha256, per-document) and,
 * when another run's file is in the folder, asserts every line is identical: run it once, restart the worker with another process count, run
 * again. Throughput goes to {@code <run>.txt}.
 */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_ML_ENDPOINT", matches = ".+")
class Tier2CorpusEvidenceTest {

    static final List<String> LABELS = List.of("person", "organization", "location", "money", "date");
    static final String[] FIRST = {"Anna", "Marcus", "Priya", "Jean", "Sofia", "Liam", "Chen", "Elena", "Omar", "Hannah", "Lucas", "Maya"};
    static final String[] LAST = {"Keller", "Tremblay", "Okafor", "Moreau", "Brandt", "Singh", "Rossi", "Larsen", "Fischer", "Nguyen", "Alvarez", "Weber"};
    static final String[] ORG = {"Northern Credit Bank", "Alpine Capital AG", "Maple Trust Corporation", "Rhine Securities GmbH", "Atlantic Clearing House",
            "Harbor Insurance Group", "Meridian Savings Bank", "Baltic Payments Ltd"};
    static final String[] CITY = {"Frankfurt", "Toronto", "Zurich", "Dublin", "Paris", "New York", "Luxembourg", "Montreal", "Amsterdam", "London"};
    static final String[] MONTH = {"January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"};

    static String sentence(Random r) {
        String p = FIRST[r.nextInt(FIRST.length)] + " " + LAST[r.nextInt(LAST.length)];
        String o = ORG[r.nextInt(ORG.length)], c = CITY[r.nextInt(CITY.length)];
        String amount = (r.nextBoolean() ? "EUR " : "USD ") + (1 + r.nextInt(900)) + "," + String.format("%03d", r.nextInt(1000));
        String date = (1 + r.nextInt(28)) + " " + MONTH[r.nextInt(12)] + " " + (2019 + r.nextInt(8));
        return switch (r.nextInt(5)) {
            case 0 -> p + " of " + o + " approved a credit line of " + amount + " for the " + c + " branch on " + date + ".";
            case 1 -> "On " + date + ", the committee in " + c + " asked " + p + " to review the exposure to " + o + " of " + amount + ".";
            case 2 -> o + " reported that " + p + " signed the settlement of " + amount + " in " + c + ".";
            case 3 -> "The audit by " + o + " found that payments of " + amount + " were released without the approval of " + p + " before " + date + ".";
            default -> p + " moved from " + c + " to " + o + " and will report on the limits policy from " + date + ".";
        };
    }

    static List<String> corpus() {
        Random r = new Random(9_2026L);
        List<String> docs = new ArrayList<>();
        for (int d = 0; d < 200; d++) {
            StringBuilder b = new StringBuilder("# Credit memo " + d + "\n\n");
            int paragraphs = 2 + r.nextInt(6);
            for (int p = 0; p < paragraphs; p++) {
                int sentences = 3 + r.nextInt(5);
                for (int s = 0; s < sentences; s++) {
                    b.append(sentence(r)).append(' ');
                }
                b.append("\n\n");
            }
            docs.add(b.toString());
        }
        return docs;
    }

    @Test
    void twoHundredDocumentsGiveTheSameRowsAndSliceHashesWhateverTheWorkersProcessCount() throws Exception {
        String endpoint = System.getenv("SUCI_TEST_ML_ENDPOINT");
        String run = System.getenv().getOrDefault("SUCI_TEST_ML_RUN", "run");
        Path dir = Path.of(System.getenv().getOrDefault("SUCI_TEST_ML_RESULTS", "."));
        Files.createDirectories(dir);
        Tier2Settings s = new Tier2Settings(List.of(), endpoint, LABELS, 0.5, "", 384, 4, Duration.ofSeconds(120), 3, Duration.ofMillis(200), 4);
        List<String> docs = corpus();
        List<String> lines = new ArrayList<>(java.util.Collections.nCopies(docs.size(), ""));
        long windows = 0;
        long t0 = System.nanoTime();
        try (Tier2Client c = Tier2Client.connect(s); ExecutorService pool = Executors.newFixedThreadPool(4)) {
            Tier2Extractor x = new Tier2Extractor(c, s);
            List<Future<Tier2Extractor.Result>> fs = new ArrayList<>();
            for (int i = 0; i < docs.size(); i++) {
                String doc = docs.get(i);
                UUID card = new UUID(0, i);
                fs.add(pool.submit(() -> x.extract(doc, card, "urn:dn:cn=Memo" + card + ",o=Bank@1")));
            }
            long rows = 0;
            for (int i = 0; i < fs.size(); i++) {
                var r = fs.get(i).get();
                windows += r.windows();
                rows += r.rows().size();
                lines.set(i, i + "\t" + r.rows().size() + "\t" + r.resultSha256() + "\t" + r.sliceSha256() + "\t" + r.fingerprint());
            }
            double secs = (System.nanoTime() - t0) / 1e9;
            Files.writeString(dir.resolve(run + ".txt"), String.format("run=%s documents=200 windows=%d rows=%d seconds=%.1f documents_per_s=%.2f windows_per_s=%.2f%n",
                    run, windows, rows, secs, 200 / secs, windows / secs));
            assertTrue(rows > 200, "the worker found mentions: " + rows);
        }
        Files.write(dir.resolve(run + ".tsv"), lines);
        try (var others = Files.list(dir)) {
            for (Path o : others.filter(p -> p.toString().endsWith(".tsv") && !p.getFileName().toString().equals(run + ".tsv")).toList()) {
                assertEquals(Files.readAllLines(o), lines, "run " + run + " differs from " + o.getFileName());
            }
        }
    }

    @Test
    void theRealWorkerRefusesAModelThatIsNotThePinnedOne() {
        String endpoint = System.getenv("SUCI_TEST_ML_ENDPOINT");
        String wrong = "0".repeat(64);
        Tier2Settings s = new Tier2Settings(List.of(), endpoint, LABELS, 0.5, wrong, 384, 1, Duration.ofSeconds(60), 2, Duration.ofMillis(100), 4);
        try (Tier2Client c = Tier2Client.connect(s)) {
            var asked = assertThrows(Tier2Client.Refused.class,
                    () -> c.entities(List.of(Passage.newBuilder().setId("0").setText("Anna Keller works in Zurich.").build()), LABELS, 0.5, wrong));
            assertTrue(asked.getMessage().contains("refused"), asked.getMessage());
            assertThrows(Tier2Client.Refused.class, () -> new Tier2Extractor(c, s).extract("Anna Keller works in Zurich.", UUID.randomUUID(), "urn:dn:cn=X,o=Bank@1"));
        }
    }
}
